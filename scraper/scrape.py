import os, re, requests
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

def scrape_jio(page):
    captured = []

    def on_response(resp):
        try:
            if "mdmdata/recharge/fetch" in resp.url:
                # Logged so the same call can be replayed for every category in the next step
                print("JIO fetch request:", resp.request.method, resp.request.post_data)
                captured.append(resp.json())
        except Exception as e:
            print("JIO response read failed:", e)

    page.on("response", on_response)
    page.goto("https://www.jio.com/selfcare/plans/mobility/",
              wait_until="networkidle", timeout=60000)
    page.wait_for_timeout(5000)  # let late XHR calls finish

    rows = {}
    for body in captured:
        for group in body.get("list", []):
            for plan in group.get("plans", []):
                row = _jio_row(plan)
                key = (row["price"], row["validity_days"], row["data_info"])
                # Same plan can appear in several categories; a duplicate key inside one
                # upsert batch would make Postgres reject the whole request
                rows.setdefault(key, row)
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
