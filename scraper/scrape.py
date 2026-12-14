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

BSNL_URL = "https://rechargeplaninfo.in/prepaid/bsnl/tamil-nadu"
# International roaming, IVR / astrology and SMS packs are not regular recharges (same idea as the Jio skip list)
BSNL_SKIP = SKIP_CATEGORIES | {"VAS", "SMS Pack", "Special"}

# Runs inside the page: finds every plan card and returns its link, name and visible text
_BSNL_CARDS_JS = r"""() => {
  const byHref = new Map();
  for (const a of document.querySelectorAll('a[href*="/plan/"]')) {
    if (!byHref.has(a.href)) byHref.set(a.href, a);
  }
  const out = [];
  for (const [href, a] of byHref) {
    // Grow from the plan link up to the largest element that still holds only this plan's links
    let card = a;
    while (card.parentElement) {
      const p = card.parentElement;
      const hrefs = new Set([...p.querySelectorAll('a[href*="/plan/"]')].map(x => x.href));
      if (hrefs.size > 1) break;
      card = p;
    }
    out.push({href: href, name: a.textContent.trim().replace(/\s+/g, ' '), text: card.innerText});
  }
  return out;
}"""

def _bsnl_category(name):
    n = name.lower()
    if "international roaming" in n:
        return "International Roaming"
    if "nepal" in n:
        return "Special"  # FRC for visitors from Nepal / Bhutan
    if "ivr" in n:
        return "VAS"
    if "sms" in n:
        return "SMS Pack"
    if "top up" in n:
        return "Top-up Voucher"
    if "frc" in n:
        return "FRC"
    if "data" in n:
        return "Data Packs"
    if "unlimited" in n:
        return "Unlimited Plans"
    return "Other"

def _bsnl_days(text):
    m = re.search(r"(\d+)\s*(day|month)", text, re.I)
    if not m:
        return 0  # "NA" (top-ups have no validity)
    return int(m.group(1)) * (30 if m.group(2).lower() == "month" else 1)  # "1 Month" counted as 30 days

def _parse_bsnl_card(card):
    # The price comes from the link (".../plan/105-data-plan-tamil-nadu"), the rest from the card text.
    # Card text order: price, validity, plan name, data, calls, SMS, description, validity, "View Plan Details"
    m = re.match(r"(\d+)", card["href"].rstrip("/").split("/")[-1])
    if not m:
        return None
    lines = [l.strip() for l in card["text"].splitlines() if l.strip()]
    t = next((i for i, l in enumerate(lines) if l == card["name"]), None)
    if t is None:
        t = next((i for i, l in enumerate(lines) if card["name"] in l), None)
    if t is None:
        return None

    after = lines[t + 1:]
    data, calls, sms = (after + ["", "", ""])[:3]
    desc = after[3] if len(after) > 3 else ""
    if desc.endswith("..."):  # the list view cuts long descriptions
        desc = desc[:-3]
        desc = desc[:desc.rfind(".") + 1]  # keep complete sentences only

    # First line that is only a validity, e.g. "30 Days", "1 Month"
    validity = next((_bsnl_days(l) for l in lines
                     if re.fullmatch(r"\d+\s*(days?|months?)", l, re.I)), 0)
    parts = [x for x in (calls, sms) if x and not x.lower().startswith("no ")]
    return {
        "operator": "BSNL",
        "price": int(m.group(1)),
        "validity_days": validity,
        # Empty string (not NULL): NULLs never conflict in the UNIQUE constraint
        "data_info": "" if data.lower().startswith("no data") else data,
        "benefits": ", ".join(parts) or desc,
        "category": _bsnl_category(card["name"]),
    }

def scrape_bsnl(page):
    # BSNL's own sites do not accept connections from GitHub's servers, so the Tamil Nadu plans are
    # read from the Recharge Plan Info page instead (a third-party site, so it can lag behind BSNL)
    resp = page.goto(BSNL_URL, wait_until="domcontentloaded", timeout=45000)
    print("BSNL", BSNL_URL, "-> status", resp.status if resp else None, "| title:", page.title())
    cards = page.evaluate(_BSNL_CARDS_JS)
    print("BSNL plan cards on the page:", len(cards))

    rows, skipped = {}, 0
    for card in cards:
        try:
            r = _parse_bsnl_card(card)
        except Exception as e:
            print("BSNL skipped one card:", e)
            continue
        if not r:
            continue
        if r["category"] in BSNL_SKIP:
            skipped += 1
            continue
        rows[(r["price"], r["validity_days"], r["data_info"])] = r

    print(f"BSNL parsed plans: {len(rows)} (skipped {skipped} in excluded categories)")
    print("BSNL per category:", dict(collections.Counter(r["category"] for r in rows.values())))
    for r in list(rows.values())[:3]:
        print("BSNL sample:", r)  # check these against the page
    if not rows:
        print("BSNL text start:", page.inner_text("body")[:800].replace("\n", " | "))
    return list(rows.values())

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
