import os, requests
from playwright.sync_api import sync_playwright

SUPABASE_URL = os.environ["SUPABASE_URL"]
SERVICE_KEY = os.environ["SUPABASE_SERVICE_KEY"]  # write access, keep in GitHub Secrets

def scrape_jio(page):
    # Discovery mode: log every JSON response that looks like plan data,
    # so we can find the real plans API and parse it in the next step.
    captured = []

    def on_response(resp):
        try:
            if "json" not in resp.headers.get("content-type", ""):
                return
            body = resp.text()
            if any(k in body.lower() for k in ("validity", "recharge", "plan")):
                captured.append((resp.url, body))
        except Exception:
            pass  # some responses cannot be read (redirects, streams)

    page.on("response", on_response)
    resp = page.goto("https://www.jio.com/selfcare/plans/mobility/",
                     wait_until="networkidle", timeout=60000)
    page.wait_for_timeout(5000)  # let late XHR calls finish

    print("JIO status:", resp.status if resp else None, "| title:", page.title())
    print("JIO html length:", len(page.content()))
    for url, body in captured:
        print("JIO JSON:", url, "| size:", len(body))
        print(body[:1500])  # first part only, enough to see the structure
    return []  # real parsing comes after we see the structure

SCRAPERS = {"JIO": scrape_jio}  # add AIRTEL, BSNL, VI the same way

def upsert(rows):
    if not rows:
        return
    r = requests.post(
        f"{SUPABASE_URL}/rest/v1/recharge_plans"
        "?on_conflict=operator,price,validity_days,data_info",
        headers={
            "apikey": SERVICE_KEY,
            "Authorization": f"Bearer {SERVICE_KEY}",
            "Content-Type": "application/json",
            "Prefer": "resolution=merge-duplicates",
        },
        json=rows,
        timeout=30,
    )
    r.raise_for_status()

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
