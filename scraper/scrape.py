import os, re, json, collections, requests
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
    data_info = " ".join(p for p in data_parts if p)
    if not data_info:
        # Fallback when primeData is missing: pull "2 GB/Day" style text from the description
        m = re.search(r"\d+(?:\.\d+)?\s*GB(?:\s*/\s*Day)?", plan.get("description") or "", re.I)
        data_info = m.group(0) if m else ""
    return {
        "operator": "JIO",
        "price": int(float(plan["amount"])),
        "validity_days": int(validity),
        # Empty string (not NULL): NULLs never conflict in a UNIQUE constraint and would create duplicates
        "data_info": data_info,
        "benefits": _clean_benefits(plan.get("description")),
        "category": plan.get("categoryLabel") or "",
    }

# Categories that are not regular recharge plans (names must match the site's category names exactly)
SKIP_CATEGORIES = {
    "International Roaming",
    "ISD",
    "In-Flight Packs",
    "IR Wi-Fi Calling",  # IR = international roaming, so skipped along with the others
}

def _walk_plans(node):
    # Yields every dict that looks like a plan, wherever it sits inside the JSON
    if isinstance(node, dict):
        if "amount" in node and "description" in node:
            yield node
        else:
            for v in node.values():
                yield from _walk_plans(v)
    elif isinstance(node, list):
        for v in node:
            yield from _walk_plans(v)

def scrape_jio(page):
    captured = []  # (url, parsed JSON) for every recharge API call the page makes

    def on_response(resp):
        try:
            if "mdmdata/recharge/" in resp.url and "json" in resp.headers.get("content-type", ""):
                captured.append((resp.url, resp.json()))
        except Exception as e:
            print("JIO response read failed:", e)

    page.on("response", on_response)
    page.goto("https://www.jio.com/selfcare/plans/mobility/prepaid-plans-list/",
              wait_until="networkidle", timeout=60000)
    page.wait_for_timeout(5000)  # let late XHR calls finish

    rows = {}
    skipped = 0
    for url, body in captured:
        plans = list(_walk_plans(body))
        top = list(body.keys())[:8] if isinstance(body, dict) else type(body).__name__
        print(f"JIO api: {url[:110]} | top-level: {top} | plans found: {len(plans)}")
        for plan in plans:
            try:
                row = _jio_row(plan)
            except Exception as e:
                print("JIO skipped one plan:", e)  # e.g. a pack without an amount
                continue
            if row["category"] in SKIP_CATEGORIES:
                skipped += 1
                continue
            key = (row["price"], row["validity_days"], row["data_info"])
            # A duplicate key inside one upsert batch would make Postgres reject the whole request
            rows.setdefault(key, row)

    by_category = collections.Counter(r["category"] or "(none)" for r in rows.values())
    print("JIO per category:", dict(by_category))
    print(f"JIO parsed plans: {len(rows)} (skipped {skipped} in excluded categories)")

    if not rows:
        # Nothing parsed: show the raw start of each response so the structure can be checked
        for url, body in captured:
            print("JIO raw:", url[:110], json.dumps(body)[:800])
    return list(rows.values())

AIRTEL_URLS = [
    "https://www.airtel.in/recharge-online",
]

def scrape_airtel(page):
    # Discovery v2: the plan pages made no plan-like JSON calls, so log ALL XHR/fetch calls,
    # the visible text, and whether the plan data is already inside the HTML
    calls = []  # (status, method, content-type, size, url, body) for every XHR/fetch response

    def on_response(resp):
        try:
            if resp.request.resource_type not in ("xhr", "fetch"):
                return
            body = resp.text()
            calls.append((resp.status, resp.request.method,
                          resp.headers.get("content-type", "")[:30], len(body), resp.url, body))
        except Exception:
            pass  # some responses cannot be read (redirects, streams)

    def report(label):
        print(f"AIRTEL [{label}] xhr/fetch calls: {len(calls)}")
        for status, method, ctype, size, url, body in calls[:40]:
            print(f"   {status} {method} {ctype} {size}b {url[:140]}")
            # Print the start of anything that smells like plan data
            if any(k in url.lower() for k in ("plan", "pack", "recharge", "browse", "offer")):
                print("      body:", body[:500].replace("\n", " "))
        calls.clear()

    page.on("response", on_response)
    try:
        for url in AIRTEL_URLS:
            resp = page.goto(url, wait_until="networkidle", timeout=60000)
            page.wait_for_timeout(5000)  # let late XHR calls finish
            html = page.content()
            print(f"AIRTEL {url} -> status {resp.status if resp else None} | title: {page.title()}")
            print("AIRTEL html:", len(html), "chars | has __NEXT_DATA__:", "__NEXT_DATA__" in html,
                  "| 'validity' count:", html.lower().count("validity"))
            print("AIRTEL visible text:", page.inner_text("body")[:800].replace("\n", " | "))
            report("on load")

            # Plans may only load after clicking "Browse plans"
            try:
                page.get_by_text(re.compile(r"browse\s*plans", re.I)).first.click(timeout=5000)
                page.wait_for_timeout(5000)
                print("AIRTEL visible text after click:",
                      page.inner_text("body")[:800].replace("\n", " | "))
                report("after Browse plans click")
            except Exception as e:
                print("AIRTEL no 'Browse plans' click possible:", str(e)[:120])
        finally:
        page.remove_listener("response", on_response)
    return []  # real parsing comes after we see the structure

SCRAPERS = {"JIO": scrape_jio, "AIRTEL": scrape_airtel}  # add BSNL, VI the same way

def upsert(rows):
    if not rows:
        return
    print("SUPABASE upsert keys:", sorted(rows[0].keys()))  # shows exactly which columns are sent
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
