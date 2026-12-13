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

AIRTEL_URL = "https://www.airtel.in/recharge-online"
AIRTEL_CIRCLE = "Tamil Nadu"  # plans differ slightly per circle; the page lists circles as chips
# Tabs to read. International Roaming and Inflight Roaming are left out on purpose, like on Jio.
AIRTEL_TABS = ["TRAI Mandated packs", "Truly Unlimited", "Data",
               "Talktime (top up voucher)", "Plan Vouchers"]
AIRTEL_SKIP = {"International Roaming", "Inflight Roaming packs"}

_PRICE_RE = re.compile(r"^₹\s?([\d,]+)$")
_VALIDITY_RE = re.compile(r"^(\d+)\s*(day|days|month|months|year|years)$", re.I)
_MORE_RE = re.compile(r"^\+\d+\s*More$", re.I)
_AIRTEL_LABELS = {"data", "validity"}  # bare label lines on the cards, not plan details

def _airtel_days(text):
    m = _VALIDITY_RE.match(text.strip())
    if not m:
        return 0
    n, unit = int(m.group(1)), m.group(2).lower()
    if unit.startswith("month"):
        return n * 30  # "1 Month" is treated as 30 days for the per-day price
    if unit.startswith("year"):
        return n * 365
    return n

def _parse_airtel_text(text, default_cat, known_cats):
    # The API payload is encrypted, so the plans are read from the rendered page text.
    # Card layout seen on the page: price, description lines, "<validity value>", "validity",
    # "Additional Benefit(s)", extra benefits, price again (button), "+N More".
    lines = [l.strip() for l in text.splitlines() if l.strip()]

    # Category headings; the row of tab labels at the top is skipped because each label is
    # followed by another label, while a real section heading is followed by a price
    cat_at, cat = [], default_cat
    for i, line in enumerate(lines):
        nxt = lines[i + 1] if i + 1 < len(lines) else ""
        if line in known_cats and nxt not in known_cats:
            cat = line
        cat_at.append(cat)

    rows = []
    for v, line in enumerate(lines):
        if line.lower() != "validity" or v < 2:
            continue
        # Walk back to the price line that starts this card
        p = v - 2
        while p >= 0 and not _PRICE_RE.match(lines[p]):
            p -= 1
        if p < 0:
            continue
        desc = lines[p + 1:v - 1]  # e.g. calls line + data line
        extra = []
        for j in range(v + 1, len(lines)):
            if _PRICE_RE.match(lines[j]) or _MORE_RE.match(lines[j]):
                break
            if lines[j].lower().startswith("additional benefit"):
                continue
            extra.append(lines[j])
        # Bare labels such as "data" are page decoration, not benefits
        desc = [d for d in desc if d.lower() not in _AIRTEL_LABELS]
        extra = [e for e in extra if e.lower() not in _AIRTEL_LABELS]
        data_info = ""
        for d in desc:
            # A real data line has a size ("25GB", "2.5GB/day") or says unlimited 5G / data;
            # calls lines never count
            if re.search(r"\d\s*(GB|MB)|unlimited\s+(5G|data)", d, re.I) and "call" not in d.lower():
                data_info = d
                break
        rows.append({
            "operator": "AIRTEL",
            "price": int(_PRICE_RE.match(lines[p]).group(1).replace(",", "")),
            "validity_days": _airtel_days(lines[v - 1]),
            "data_info": data_info,  # empty string, not NULL (see the Jio rows)
            "benefits": ", ".join(desc + extra),
            "category": cat_at[p],
        })
    return rows

def _airtel_click(page, text):
    # Tries several locators; chips and tabs can sit inside horizontally scrolled rows
    candidates = [
        page.get_by_text(text, exact=True).first,
        page.get_by_role("button", name=text).first,
        page.get_by_role("tab", name=text).first,
    ]
    for loc in candidates:
        try:
            loc.scroll_into_view_if_needed(timeout=3000)
            loc.click(timeout=4000, force=True)
            return True
        except Exception:
            continue
    return False

def _airtel_scroll_collect(page, collect):
    # Cards may be added lazily or virtualized while scrolling, so the page text is read after every step
    y = 0
    for _ in range(80):
        page.evaluate("y => window.scrollTo(0, y)", y)
        page.wait_for_timeout(600)
        collect()
        height = page.evaluate("document.body.scrollHeight")
        if y + 720 >= height:  # 720 = default viewport height, so this is the bottom
            break
        y += 600  # smaller than the viewport, so no card is skipped between steps
    page.evaluate("window.scrollTo(0, 0)")

def scrape_airtel(page):
    api_calls = []  # packs API URLs, logged to see which circleId the page used

    def on_request(req):
        if "get/combined/packs" in req.url:
            api_calls.append(req.url)

    known = set(AIRTEL_TABS) | AIRTEL_SKIP
    rows = {}
    state = {"cat": AIRTEL_TABS[0]}

    def collect():
        found = _parse_airtel_text(page.inner_text("body"), state["cat"], known)
        for r in found:
            if r["category"] in AIRTEL_SKIP:
                continue
            key = (r["price"], r["validity_days"], r["data_info"])
            rows.setdefault(key, r)  # the same card can show up in several sections
        if found:
            state["cat"] = found[-1]["category"]  # carry the section over to the next scroll step

    page.on("request", on_request)
    try:
        page.goto(AIRTEL_URL, wait_until="networkidle", timeout=60000)
        page.wait_for_timeout(4000)

        if _airtel_click(page, AIRTEL_CIRCLE):
            page.wait_for_timeout(5000)  # the packs API is called again for the new circle
        else:
            print("AIRTEL circle click failed; chip html:", page.evaluate(
                """name => {
                    const el = [...document.querySelectorAll('*')]
                        .find(e => e.children.length === 0 && e.textContent.trim() === name);
                    return el ? el.parentElement.outerHTML.slice(0, 400) : 'not found';
                }""", AIRTEL_CIRCLE))
        print("AIRTEL packs API calls:", [u.split("?")[-1] for u in api_calls])

        _airtel_scroll_collect(page, collect)

        # A section that is still empty may render its cards only after its tab is opened
        for tab in AIRTEL_TABS:
            if any(r["category"] == tab for r in rows.values()):
                continue
            if _airtel_click(page, tab):
                page.wait_for_timeout(2500)
                _airtel_scroll_collect(page, collect)
            if not any(r["category"] == tab for r in rows.values()):
                lines = [l.strip() for l in page.inner_text("body").splitlines() if l.strip()]
                at = [i for i, l in enumerate(lines) if l == tab]
                print(f"AIRTEL section '{tab}' is empty; text after its heading:",
                      " | ".join(lines[at[-1] + 1:at[-1] + 25]) if at else "heading not found")
    finally:
        page.remove_listener("request", on_request)

    by_cat = collections.Counter(r["category"] for r in rows.values())
    print("AIRTEL per category:", dict(by_cat))
    for r in list(rows.values())[:3]:
        print("AIRTEL sample:", r)  # check these against the live page
    no_data = [r for r in rows.values() if not r["data_info"]]
    print(f"AIRTEL plans without data_info: {len(no_data)}, e.g.",
          [(r["price"], r["benefits"][:60]) for r in no_data[:3]])
    if not rows:
        print("AIRTEL text start:", page.inner_text("body")[:1500].replace("\n", " | "))
    return list(rows.values())

BSNL_URLS = [
    "https://www.chennai.bsnl.co.in/",                    # Tamil Nadu (Chennai) circle site, lists the tariff PDFs
    "https://calcutta.bsnl.co.in/Mobile_Prepaid_STV.php",  # HTML tariff page of another circle (structure sample)
        "https://www.bsnl.co.in/",                             # national site, to find its plan vouchers page
]

# Tariff PDFs published by the Chennai circle (found by search; the file name carries the date)
BSNL_PDFS = [
    "https://www.chennai.bsnl.co.in/mobile_tarrifs/Plan_Vouchers_24_07_2025.pdf",
]

def _bsnl_probe(url):
    # Plain HTTP request without a browser: tells a blocked/unreachable server apart from a slow page
    try:
        r = requests.get(url, timeout=20, verify=False, headers={"User-Agent": "Mozilla/5.0"})
        print(f"BSNL probe {url} -> {r.status_code} | {len(r.content)} bytes"
              f" | type: {r.headers.get('content-type', '')[:40]}")
    except Exception as e:
        print(f"BSNL probe {url} failed: {type(e).__name__}: {str(e)[:120]}")

def scrape_bsnl(page):
    # Discovery mode: BSNL plans differ per circle and are often published as PDFs,
    # so first log what each candidate page offers (links, tables, JSON calls)
    # Some BSNL sites have broken certificate chains, so this context skips HTTPS checks;
    # only public pages are read and nothing is sent
    for url in BSNL_URLS + BSNL_PDFS:
        _bsnl_probe(url)  # plain HTTP check, no browser

    ctx = page.context.browser.new_context(ignore_https_errors=True)
    bpage = ctx.new_page()
    calls = []  # (status, url, body start) for JSON XHR/fetch responses

    def on_response(resp):
        try:
            if resp.request.resource_type in ("xhr", "fetch") and "json" in resp.headers.get("content-type", ""):
                calls.append((resp.status, resp.url[:140], resp.text()[:300].replace("\n", " ")))
        except Exception:
            pass  # some responses cannot be read (redirects, streams)

    bpage.on("response", on_response)
    try:
        for url in BSNL_URLS:
            calls.clear()
            try:
                # BSNL pages may never reach "networkidle" (the 60 s timeouts), so only wait for the DOM
                resp = bpage.goto(url, wait_until="domcontentloaded", timeout=30000)
                bpage.wait_for_timeout(5000)  # let late XHR calls finish
            except Exception as e:
                print(f"BSNL {url} failed: {str(e)[:150]}")
                continue
            html = bpage.content()
            print(f"BSNL {url} -> status {resp.status if resp else None} | title: {bpage.title()}")
            print("BSNL html:", len(html), "chars | 'validity' count:", html.lower().count("validity"),
                  "| <table> count:", html.lower().count("<table"))
            print("BSNL visible text:", bpage.inner_text("body")[:600].replace("\n", " | "))

            # Links that may lead to the plans (PDF tariffs, voucher pages)
            links = bpage.eval_on_selector_all(
                "a[href]", "els => els.map(e => [e.innerText.trim().slice(0, 50), e.href])")
            wanted = [l for l in links if re.search(r"\.pdf|plan|voucher|tariff|prepaid|stv", l[1], re.I)]
            for text, href in wanted[:20]:
                print("BSNL link:", text, "->", href)
            for status, u, body in calls[:5]:
                print("BSNL json:", status, u, body)
    finally:
        ctx.close()
    return []  # real parsing comes after we see the structure

SCRAPERS = {"JIO": scrape_jio, "AIRTEL": scrape_airtel, "BSNL": scrape_bsnl}  # add VI the same way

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
