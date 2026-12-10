import os, requests
from playwright.sync_api import sync_playwright

SUPABASE_URL = os.environ["SUPABASE_URL"]
SERVICE_KEY = os.environ["SUPABASE_SERVICE_KEY"]  # write access, keep in GitHub Secrets

def scrape_jio(page):
    # TODO: open the operator plans page and parse cards.
    # Selectors must be verified against the live site.
    plans = []
    return plans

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
    for name, fn in SCRAPERS.items():
        try:
            upsert(fn(page))
        except Exception as e:
            print(f"{name} failed: {e}")  # one operator failing should not stop others
    browser.close()
