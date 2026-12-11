import os, re, base64, urllib.parse, requests
from playwright.sync_api import sync_playwright

# Keep scheme + host only: the Supabase dashboard shows ".../rest/v1" but we add the path ourselves
_m = re.match(r"^https?://[^/]+", os.environ["SUPABASE_URL"].strip())
if not _m:
    raise SystemExit("SUPABASE_URL secret is empty or not a valid URL")
SUPABASE_URL = _m.group(0)
SERVICE_KEY = os.environ["SUPABASE_SERVICE_KEY"]  # write access, keep in GitHub Secrets

def _headers():
    return {"apikey": SERVICE_KEY, "Authorization": f"Bearer {SERVICE_KEY}"}

def check_supabase():
    # Verifies URL + service key + table in one call, before any scraping starts
    r = requests.get(f"{SUPABASE_URL}/rest/v1/recharge_plans?select=id&limit=1",
                     headers=_headers(), timeout=30)
    print("SUPABASE check:", r.status_code, r.text[:200])
    if not r.ok:
        raise SystemExit("Supabase check failed (401/403 = wrong key, 404 = table missing)")

def _clean_benefits(desc):
    # Collapse the multi-line description into one readable line
    return re.sub(r"\s+", " ", (desc or "").replace("Benefits:", "")).strip()

def _jio_row(plan):
    prime = plan.get("primeData") or {}
    validity = str(prime.get("offerBenefits3") or "")
    if not validity.isdigit():
        # Fallback: "... Validity - 28 days" inside the description text
        m = re.search(r"Validity\s*-\s*(\d+)", plan.get("description") or "")
        validity = m.group(1) if m else "0"
    data_parts = [prime.get("offerBenefits1"), prime.get("offerBenefits2")]
    return {
        "operator": "JIO",
        "price": int(float(plan["amount"])),
        "validity_days": int(validity),
        # Empty string (not NULL): NULLs never conflict in a UNIQUE constraint and would create duplicates
        "data_info": " ".join(p for p in data_parts if p),
        "benefits": _clean_benefits(plan.get("description")),
        "category": plan.get("categoryLabel") or "",
    }

JIO_PLANS_URL = "https://www.jio.com/selfcare/plans/mobility/prepaid-plans-list/"

# Fallback list, used only if the categories API response is not captured
JIO_CATEGORIES = [
    "TRAI Mandated Packs", "Popular Plans", "Unlimited Plans", "Youth & Gaming",
    "Unlimited 5G upgrade", "Entertainment Plans", "Annual and long term plans",
    "Data Packs", "4G Feature Phone Addon", "International Roaming",
    "4G Feature Phone Plan", "ISD", "In-Flight Packs", "IR Wi-Fi Calling",
    "Top-up Voucher", "JioLink", "JioSaavn Pro", "Value",
]

# Categories that are not regular recharge plans (names must match the site's category names exactly)
SKIP_CATEGORIES = {
    "International Roaming",
    "ISD",
    "In-Flight Packs",
    "IR Wi-Fi Calling",  # IR = international roaming, so skipped along with the others
}

def _jio_category_url(name):
    cat_id = base64.b64encode(name.encode()).decode()
    return (f"{JIO_PLANS_URL}?category={urllib.parse.quote(name)}"
            f"&categoryId={urllib.parse.quote(cat_id, safe='=')}")

def _jio_categories(page):
    # Reads the live category list from the site, so new categories are picked up automatically
    found = []

    def on_response(resp):
        try:
            if "mdmdata/recharge/categories" in resp.url:
                found.extend(resp.json())
        except Exception as e:
            print("JIO categories read failed:", e)

    page.on("response", on_response)
    try:
        page.goto("https://www.jio.com/selfcare/plans/mobility/",
                  wait_until="networkidle", timeout=60000)
        page.wait_for_timeout(3000)
    finally:
        page.remove_listener("response", on_response)
    return found or JIO_CATEGORIES

def _load_jio_category(page, name, bucket):
    seen = []  # every XHR/fetch call made while the page loads (debug output)

    def on_response(resp):
        try:
            if resp.request.resource_type not in ("xhr", "fetch"):
                return
            seen.append(f"{resp.status} {resp.request.method} {resp.url[:140]}")
            if "json" in resp.headers.get("content-type", ""):
                body = resp.json()
                # Any JSON that carries a plans list counts, whatever the endpoint is called
                if isinstance(body, dict) and body.get("list"):
                    bucket.append(body)
        except Exception as e:
            print("JIO response read failed:", e)

    page.on("response", on_response)
    try:
        page.goto(_jio_category_url(name), wait_until="networkidle", timeout=60000)
        page.wait_for_timeout(3000)  # let late XHR calls finish
    finally:
        page.remove_listener("response", on_response)

    if not bucket:
        # Shows whether the page redirected, or which calls it made instead
        print(f"JIO '{name}': nothing captured | final url: {page.url} | title: {page.title()}")
        for line in seen[:25]:
            print("   xhr:", line)

def scrape_jio(page):
    rows = {}
    for name in _jio_categories(page):
        if name in SKIP_CATEGORIES:
            continue
        bucket = []
        ctx = page.context.browser.new_context()  # fresh storage per category, in case the site caches plans locally
        try:
            _load_jio_category(ctx.new_page(), name, bucket)
        except Exception as e:
            print(f"JIO category '{name}' failed: {e}")  # keep going with the other categories
            continue
        finally:
            ctx.close()

        before = len(rows)
        for body in bucket:
            for group in body.get("list", []):
                for plan in group.get("plans", []):
                    try:
                        row = _jio_row(plan)
                    except Exception as e:
                        print("JIO skipped one plan:", e)  # e.g. a pack without an amount
                        continue
                    key = (row["price"], row["validity_days"], row["data_info"])
                    # Same plan can appear in several categories; a duplicate key inside
                    # one upsert batch would make Postgres reject the whole request
                    rows.setdefault(key, row)
        print(f"JIO category '{name}': {len(bucket)} responses, {len(rows) - before} new plans")

    print("JIO parsed plans:", len(rows))
    return list(rows.values())

SCRAPERS = {"JIO": scrape_jio}  # add AIRTEL, BSNL, VI the same way

def upsert(rows):
    if not rows:
        return
    r = requests.post(
        f"{SUPABASE_URL}/rest/v1/recharge_plans"
        "?on_conflict=operator,price,validity_days,data_info",
        headers={
            **_headers(),
            "Content-Type": "application/json",
            "Prefer": "resolution=merge-duplicates",
        },
        json=rows,
        timeout=30,
    )
    if not r.ok:
        print("SUPABASE upsert error:", r.status_code, r.text[:500])  # raise_for_status hides the body
    r.raise_for_status()

check_supabase()  # fail fast if URL / key / table is wrong

with sync_playwright() as p:
    browser = p.chromium.launch()
    page = browser.new_page()
    total = 0
    for name, fn in SCRAPERS.items():
        try:
            rows = fn(page)
            print(f"{name}: scraped {len(rows)} plans")
            upsert(rows)
            total += len(rows)
        except Exception as e:
            print(f"{name} failed: {e}")  # one operator failing should not stop others
    browser.close()

# Fail the run when nothing was written, so a green check can never hide an empty scrape
if total == 0:
    raise SystemExit("No plans were scraped; nothing was written to Supabase")
