#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
SeasonVar catalog service — prototype (server side of the `seasonvar` TV Agent module).

Stdlib only, in the relay stack style. The service holds the seasonvar.ru
session (guest now, Vol's Premium account later) on the SERVER; the TV never
sees credentials or cookies. It exposes small JSON endpoints the future
Android module renders:

  GET /api/updates            -> today's updates (RSS, cached)
  GET /api/search?q=<text>    -> [{id, title, url, poster}]
  GET /api/top?period=day|week|month[&quality=fhd|hd|subs] -> site top
  GET /api/soon               -> «Скоро на сайте» (/?mode=soon), 0.4.9
  GET /api/catalog?...[&fhd=1&hd=1&subs=1] -> quality filters, 0.4.9
  GET /api/card?url=..[&page_id=..] -> serial card + serialinfo meta, flat
  GET /api/cardmeta?ids=1,2,.. -> ready-cache meta map (enqueues the rest)
  GET /api/serial/<page-id>   -> card: meta + translations + episodes
                                 (episode.file = direct mp4 URL the site's
                                  own Playerjs would play, decoded from the
                                  playlist the site itself serves)

Auth hook (NOT exercised in the prototype — no credentials yet):
  if env SEASONVAR_LOGIN / SEASONVAR_PASSWORD are present, login() POSTs the
  site's own form (/?mod=login, fields login/password) once and keeps the
  session cookies in memory + an optional cookie file on the server only.

Session states (corrected 2026-12-29 after a live sign-in check of Vol's
saved account): "guest" | "account" | "premium". The saved account is an
ordinary account WITHOUT active Premium (profile has no Premium badge or
date; /premium only offers purchase — 299 RUB/mo at check time), so
"premium" is reported ONLY when _detect_premium() actually finds a
Premium marker/date in the logged-in pages — never by default. The real
value of the account session for this module is /resume ("Хочу
посмотреть" / "Посмотрел" lists and history), not quality: the
authorized player has no quality dropdown, only an HD toggle/indicator,
and quality is labelled per episode in playlist titles ("1 серия
SD/FullHD") — the UI therefore shows episode titles verbatim.

Verified live 2026-12-29 against seasonvar.ru (guest session):
  - /search?q= works, results in .pgs-search-wrap
  - /rss.php works (updates feed)
  - serial page carries `var pl = {'0': "/playls2/<secureMark>/trans/<id>/plist.txt?time=.."}`
    per translation; the playlist requires the cookies set by the serial page
    (403 without them) and returns JSON episodes whose `file` field is the
    Playerjs obfuscation: '#2' + base64 chunks interleaved with fake chunks
    that decode to "ololo"; concatenating the real chunks and base64-decoding
    yields the direct mp4 URL (plain mp4 on the site's CDN, no DRM seen).
Premium differences (HD/FullHD variants, no preroll ads, downloads) are per
the public /premium page and are NOT verified until Vol's login is connected.
"""
import base64
import hashlib
import json
import html as _html
import os
import re
import sys
import threading
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    from seasonvar_meta import Enricher, MetaCache, parse_serialinfo
except ImportError:  # loaded by path, this file's directory not on sys.path
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from seasonvar_meta import Enricher, MetaCache, parse_serialinfo

BASE = "https://seasonvar.ru"
UA = ("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
      "Chrome/120 Safari/537.36")
CACHE_DIR = os.environ.get("SEASONVAR_CACHE",
                           os.path.join(os.path.dirname(__file__), ".cache"))
CACHE_TTL = 600  # seconds

os.makedirs(CACHE_DIR, exist_ok=True)

_cj = CookieJar()
_opener = urllib.request.build_opener(
    urllib.request.HTTPCookieProcessor(_cj))
_opener.addheaders = [("User-Agent", UA)]
# The cookie jar and opener are shared by every handler thread
# (ThreadingHTTPServer) and cookie mutation during concurrent opens
# is not thread-safe, so the OPEN of every site request serializes
# on this lock (0.4.9). Since 0.5.0 only the open is under the lock:
# cookies are extracted and sent during open(), while the body read
# that follows touches only that response's own stream — holding
# the lock across the whole read (the pre-0.5.0 shape) let one slow
# page serialize every other fetch behind it, and a resolve queued
# behind two such reads outlived the player's whole budget
# (Qwen audit #4). The catalog POST keeps its longer timeout: it
# returns the site's whole filtered list in one body.
_FETCH_LOCK = threading.Lock()
FETCH_TIMEOUT = 15        # one page/playlist fetch (was 25)
CATALOG_POST_TIMEOUT = 60  # the whole-list catalog POST, unchanged
_logged_in = False
_premium_until = None  # set only when a Premium date is actually seen


def _unescape(text):
    """Decode HTML entities in site text (0.5.0): the top/search
    blocks carry titles like «Harry Potter and the
    Philosopher&#039;s Stone» — the entity reached the TV verbatim.
    Applied to title fields at parse time; None passes through."""
    if text is None:
        return None
    return _html.unescape(text)


def session_state():
    """guest | account | premium — premium ONLY on positive detection."""
    if not _logged_in:
        return "guest"
    return "premium" if _premium_until else "account"


def _detect_premium():
    """Look for a real Premium marker in a logged-in page. Conservative:
    an explicit "Premium/Премиум до <date>" style marker or a premium
    account badge; absence of a marker means ordinary account (this is
    the verified state of Vol's saved account, 2026-12-29). Untested
    against a truly Premium account — no such credentials exist here."""
    global _premium_until
    try:
        html = fetch(BASE + "/")
    except Exception:
        return
    m = re.search(r"(?:Premium|Премиум)[^<]{0,40}?(\d{2}\.\d{2}\.\d{4})", html)
    if m:
        _premium_until = m.group(1)


def login():
    """POST the site's own login form if credentials are configured.

    Credentials come only from the server environment (set by the owner via
    the secure setup flow); they are never accepted from clients and never
    logged. Returns True when a login POST was performed. Untested until
    Vol connects his account — the guest path below is what is verified.
    """
    global _logged_in
    user = os.environ.get("SEASONVAR_LOGIN")
    pw = os.environ.get("SEASONVAR_PASSWORD")
    if not user or not pw:
        return False
    data = urllib.parse.urlencode({"login": user, "password": pw}).encode()
    req = urllib.request.Request(BASE + "/?mod=login", data=data)
    with _FETCH_LOCK:
        resp = _opener.open(req, timeout=FETCH_TIMEOUT)
    resp.read()
    resp.close()
    _logged_in = True
    _detect_premium()
    return True


def fetch(url, referer=None):
    req = urllib.request.Request(url)
    if referer:
        req.add_header("Referer", referer)
    with _FETCH_LOCK:
        resp = _opener.open(req, timeout=FETCH_TIMEOUT)
    with resp:
        return resp.read().decode("utf-8", "replace")


# ------------------------------------------------------------- card meta
def _fetch_serialinfo(page_id):
    """Tooltip HTML for one serial, through the same opener (UA +
    session cookies) as every other page fetch."""
    return fetch(BASE + "/serialinfo/%s/" % page_id)


_meta_cache = MetaCache(CACHE_DIR)
_enricher = Enricher(_meta_cache, _fetch_serialinfo)


def _page_id_from_url(url):
    m = re.search(r"/serial-(\d+)-", url or "")
    return int(m.group(1)) if m else None


def _with_meta(item, source_wins=False):
    """Copy of item plus ready-cache meta fields (description excluded:
    it belongs to /api/card only). No network. With source_wins, a
    non-None field already on the item beats the cached one."""
    page_id = item.get("page_id")
    meta = _meta_cache.get(page_id) if page_id is not None else None
    if not meta:
        return item
    out = dict(item)
    for k, v in meta.items():
        if k == "description":
            continue
        if source_wins and out.get(k) is not None:
            continue
        out[k] = v
    return out


def _meta_for_card(page_id):
    """Meta for /api/card: ready cache, else ONE synchronous serialinfo
    fetch (result cached, negatives included). Any failure yields {}
    -- the card still answers with what the season page gave."""
    meta = _meta_cache.get(page_id)
    if meta is not None:
        return meta
    try:
        meta = parse_serialinfo(_fetch_serialinfo(page_id))
        _meta_cache.put(page_id, meta)
        return meta
    except Exception:
        return {}


def _format_votes(count):
    """25000 -> '25 000 оценок', 771 -> '771 оценка' (Russian plurals)."""
    n = int(count)
    grouped = "{:,}".format(n).replace(",", " ")
    if 11 <= n % 100 <= 14:
        word = "оценок"
    elif n % 10 == 1:
        word = "оценка"
    elif 2 <= n % 10 <= 4:
        word = "оценки"
    else:
        word = "оценок"
    return "%s %s" % (grouped, word)


def cached(key, ttl, producer):
    # The filename is a readable ASCII prefix plus a hash of the FULL
    # key: sanitising alone collided distinct keys whose non-ASCII
    # characters all became "_" ("дюна"/"окно", "Куба"/"Перу").
    is_json = key.endswith(".json")
    base_key = key[:-len(".json")] if is_json else key
    prefix = re.sub(r"[^A-Za-z0-9_.-]", "_", base_key)[:24] or "cache"
    digest = hashlib.sha256(key.encode("utf-8")).hexdigest()[:32]
    filename = prefix + "-" + digest + (".json" if is_json else "")
    path = os.path.join(CACHE_DIR, filename)
    if os.path.exists(path) and time.time() - os.path.getmtime(path) < ttl:
        try:
            with open(path, encoding="utf-8") as f:
                return json.load(f)
        except Exception:
            pass  # corrupt/truncated entry is a cache miss, not an error
    data = producer()
    # Atomic write (0.4.9): a concurrent reader that opened the file
    # mid-write used to parse truncated JSON; tmp file in the same
    # directory + os.replace makes the swap atomic.
    tmp = "%s.tmp-%d-%d" % (path, os.getpid(), threading.get_ident())
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    os.replace(tmp, path)
    return data


# ---------------------------------------------------------------- updates
def _studio_from_title(title):
    """Voice studio from an RSS update title (0.4.9): the site's
    update titles end with the studio in parentheses, e.g.
    «… (3 серия) (LostFilm)». Conservative: only the LAST
    parenthesised group qualifies, and never a year, a season or an
    episode marker — anything else stays unknown (no badge)."""
    groups = re.findall(r"\(([^()]*)\)\s*$", title or "")
    if not groups:
        return None
    g = groups[-1].strip()
    if not g or re.fullmatch(r"\d{4}", g):
        return None
    if "сери" in g or "сезон" in g:
        return None
    return g


def get_updates(limit=60):
    def produce():
        xml = fetch(BASE + "/rss.php")
        root = ET.fromstring(xml)
        out = []
        for item in root.iter("item"):
            title = (item.findtext("title") or "").strip()
            entry = {
                "title": title,
                "url": (item.findtext("link") or "").strip(),
                "date": (item.findtext("pubDate") or "").strip(),
            }
            studio = _studio_from_title(title)
            if studio:
                entry["studio"] = studio
            out.append(entry)
            if len(out) >= limit:
                break
        return out
    out = []
    for item in cached("updates.json", CACHE_TTL, produce):
        item = dict(item)
        page_id = _page_id_from_url(item.get("url"))
        if page_id is not None:
            item["page_id"] = page_id
        out.append(item)
    return out


# ----------------------------------------------------------------- search
def get_search(query):
    def produce():
        html = fetch(BASE + "/search?" + urllib.parse.urlencode({"q": query}))
        out = []
        for href, pid, img, info in re.findall(
                r'<a href="(/serial-(\d+)-[^"]+\.html)" class="pst">\s*'
                r'<img src="([^"]*)"[^>]*>\s*</a>\s*'
                r'<div class="pgs-search-info">(.*?)</div>', html, re.S):
            links = re.findall(r'<a href="[^"]+">([^<]+)</a>', info)
            seasons = re.search(r"Сезонов:\s*(\d+)", info)
            out.append({
                "page_id": int(pid),
                "title": _unescape(links[0].strip()) if links else "",
                "title_en": _unescape(links[1].strip()) if len(links) > 1 else None,
                "seasons": int(seasons.group(1)) if seasons else None,
                "url": BASE + href,
                # Same small-variant trap as the top blocks (see
                # _canonical_poster): search <img> tags are keyed by
                # oblojka/small/<id>.jpg, which the CDN may 404.
                "poster": _canonical_poster(
                    ("https:" + img) if img.startswith("//") else img,
                    int(pid)),
            })
        return out
    items = cached("search_" + query.lower() + ".json", CACHE_TTL, produce)
    return [_with_meta(item, source_wins=True) for item in items]


# -------------------------------------------------------------------- top
TOP_PERIODS = {"day": 1, "week": 7, "month": 31}


def _parse_search_wrap(html):
    """Items from .pgs-search-wrap blocks (search/top markup), in the
    page's own order. The top page's 1080/HD/CC/RU marks are filter
    checkboxes, not per-card badges -- they are not parsed here."""
    anchors = list(re.finditer(
        r'<a href="(/serial-(\d+)-[^"]+\.html)"[^>]*>\s*<img', html))
    out = []
    for i, m in enumerate(anchors):
        end = anchors[i + 1].start() if i + 1 < len(anchors) else len(html)
        segment = html[m.start():end]
        img = re.search(r'<img[^>]+src="([^"]*)"', segment)
        info_m = re.search(
            r'<div class="pgs-search-info">(.*?)</div>', segment, re.S)
        info = info_m.group(1) if info_m else ""
        links = re.findall(r'<a href="[^"]+">([^<]+)</a>', info)
        seasons = re.search(r"Сезонов:\s*(\d+)", info) or re.search(
            r"\((\d+)\s+сезон[а-я]*\)", info)
        poster = img.group(1) if img else None
        if poster and poster.startswith("//"):
            poster = "https:" + poster
        poster = _canonical_poster(poster, int(m.group(2)))
        out.append({
            "page_id": int(m.group(2)),
            "title": _unescape(links[0].strip()) if links else "",
            "title_en": _unescape(links[1].strip()) if len(links) > 1 else None,
            "seasons": int(seasons.group(1)) if seasons else None,
            "url": BASE + m.group(1),
            "poster": poster,
        })
    return out


def _canonical_poster(poster, page_id):
    """The search/top blocks key their <img> by the oblojka SMALL
    variant (oblojka/small/<id>.jpg) -- and that variant is not
    guaranteed to exist: live check 2026-12-30, serial 51841
    («Один за всех»): oblojka/small/51841.jpg -> 404 while
    oblojka/51841.jpg -> 200 (50 052 B JPEG). The TV used the small
    URL as-is, the CDN answered 404 and the tile stayed a plain
    placeholder. Every oblojka URL is therefore normalised to the
    canonical address the site itself keys by page id -- the same
    URL the catalog and /api/card already serve. Non-oblojka URLs
    (another host, another path) pass through untouched."""
    if poster and page_id and re.match(
            r"^(?:https?:)?//cdn\.svstat\.net/oblojka/", poster):
        return "https://cdn.svstat.net/oblojka/%d.jpg" % page_id
    return poster


def _quality_id_set(quality):
    """Page ids matching one quality flag, from the site's own
    catalog filter (0.4.9). The top page carries no per-item quality
    marks in its HTML — its fhdTop/hdTop/subTop checkboxes filter in
    the browser — so the service intersects the top list with the
    catalog's filtered id set instead of inventing marks."""
    flag = {"fhd": (True, False, False), "hd": (False, True, False),
            "subs": (False, False, True)}[quality]
    items = cached("catalogq_%s.json" % quality, CACHE_TTL,
                   lambda: _fetch_catalog_list("all", None, None, None,
                                               "added", *flag))
    return {it["page_id"] for it in items}


def get_top(period="day", quality=None):
    if period not in TOP_PERIODS:
        raise ValueError("bad_period")
    if quality is not None and quality not in ("fhd", "hd", "subs"):
        raise ValueError("bad_quality")

    def produce():
        html = fetch(BASE + "/?mode=top&period=%d" % TOP_PERIODS[period])
        return _parse_search_wrap(html)

    items = cached("top_" + period + ".json", CACHE_TTL, produce)
    if quality:
        ids = _quality_id_set(quality)
        items = [it for it in items if it.get("page_id") in ids]
    return [_with_meta(item, source_wins=True) for item in items]


# ------------------------------------------------------------------ soon
def get_soon():
    """«Скоро на сайте» (/?mode=soon), the site's own upcoming list
    (0.4.9). Same .pgs-search-wrap markup as search/top; the info
    block additionally carries the original title, an optional
    «Премьера» marker and «Ориентировочная дата выхода: DD.MM.YYYY».
    Dates are the site's own estimates — passed through verbatim."""
    def produce():
        html = fetch(BASE + "/?mode=soon")
        out = []
        for href, pid, img, info in re.findall(
                r'<a href="(/serial-(\d+)-[^"]+\.html)" class="pst">\s*'
                r'<img src="([^"]*)"[^>]*>\s*</a>\s*'
                r'<div class="pgs-search-info">(.*?)</div>', html, re.S):
            pid = int(pid)
            links = re.findall(r'<a href="[^"]+">([^<]+)</a>', info)
            date = re.search(r"Ориентировочная дата выхода:\s*([\d.]+)", info)
            out.append({
                "page_id": pid,
                "title": _unescape(links[0].strip()) if links else "",
                "title_en": _unescape(links[1].strip()) if len(links) > 1 else None,
                "url": BASE + href,
                "poster": _canonical_poster(img, pid),
                "date": ("Ориентировочная дата выхода: " + date.group(1))
                        if date else None,
                "premiere": "Премьера" in info,
            })
        return out

    items = cached("soon.json", CACHE_TTL, produce)
    return [_with_meta(item, source_wins=True) for item in items]


# ---------------------------------------------------------------- catalog
# The site's own catalog filter is a JS form on the home page whose
# handler (svfunc.fChange/fShowResult in main.min.js) POSTs the filter
# object to /index.php; the count call (countFilter=yes) returns the
# plain number of matches and the result call returns the WHOLE filtered
# list as plain anchors <a data-id href="/serial-….html">title</a>
# grouped under alphabet tabs -- no posters, no ratings, NO server-side
# pagination (verified live from rs8000 2026-12-29: only=rus -> 7727,
# only=eng -> 26536, all -> 34263, genre 6 -> 3480, year 2024 -> 2341,
# country США -> 6927; result for rus = 1.25 MB / 7727 anchors).
# The service therefore parses the full list once (cached, TTL 600 s)
# and paginates it HERE; posters are derived from the id, the same URL
# the site's /serialinfo/<id>/ tooltip serves:
# //cdn.svstat.net/oblojka/<id>.jpg (verified live 2026-12-29).
GENRES = [
    (19, "Discovery&BBC"), (1, "анимационные"), (18, "аниме"),
    (5, "боевики"), (6, "детективы"), (13, "документальные"),
    (8, "драмы"), (14, "исторические"), (17, "комедия"),
    (9, "криминальные"), (4, "мелодрамы"), (15, "мистические"),
    (10, "отечественные"), (11, "приключения"), (20, "реалити-шоу"),
    (12, "семейные"), (21, "театр"), (16, "триллеры"), (7, "ужасы"),
    (2, "фантастические"), (3, "фэнтези"),
]
# Country <option> values of the site's filter, verbatim (107; the site
# itself carries a corrupted "США<text>" option and the Мексикa/Мексика
# and Таиланд/Тайланд duplicates -- values kept as the site's DB has
# them, the corrupted one restored to "США").
COUNTRIES = ["Австралия", "Австрия", "Азербайджан", "Аргентина", "Армения", "Бангладеш", "Беларусь", "Белиз", "Бельгия", "Болгария", "Босния и Герцеговина", "Бразилия", "Великобритания", "Венгрия", "Венесуэла", "Вьетнам", "Гватемала", "Германия", "Голландия", "Гонконг", "Греция", "Грузия", "Дания", "Доминика", "Доминикана", "Египет", "Израиль", "Индия", "Индонезия", "Иордания", "Ирак", "Иран", "Ирландия", "Исландия", "Испания", "Италия", "Казахстан", "Камерун", "Канада", "Катар", "Кения", "Кипр", "Китай", "Колумбия", "Корея Северная", "Корея Южная", "Коста-Рика", "Куба", "Кувейт", "Кыргызстан", "Латвия", "Ливан", "Литва", "Люксембург", "Малайзия", "Мальта", "Марокко", "Мексикa", "Мексика", "Молдова", "Монголия", "Нигерия", "Нидерланды", "Новая Зеландия", "Норвегия", "ОАЭ", "Оман", "Пакистан", "Перу", "Польша", "Португалия", "Пуэрто Рико", "Россия", "Румыния", "Саудовская Аравия", "Сербия", "Сингапур", "Сирия", "Словакия", "Словения", "СССР", "США", "Судан", "Таиланд", "Тайвань", "Тайланд", "Тунис", "Турция", "Узбекистан", "Украина", "Уругвай", "Филиппины", "Финляндия", "Франция", "ФРГ", "Хорватия", "Черногория", "Чехия", "Чехословакия", "Чили", "Швейцария", "Швеция", "Шотландия", "Эстония", "ЮАР", "Югославия", "Япония"]
YEARS = list(range(2027, 1948, -1))  # the site's year <select>: 2027..1949
# our sort key -> (site sortTo value, russian label); site values are
# the <option> values of its sort select (name/kinopoisk/imdb/god/view/
# newest), labels its option texts.
SORTS = {
    "added": ("newest", "По добавлению"),
    "popularity": ("view", "По популярности"),
    "kinopoisk": ("kinopoisk", "По Кинопоиску"),
    "imdb": ("imdb", "По IMDb"),
    "year": ("god", "По году"),
    "title": ("name", "По названию"),
}
ORIGINS = {
    "all": ("", "Все сериалы"),
    "russian": ("rus", "Российские"),
    "foreign": ("eng", "Зарубежные"),
}
CATALOG_PER_PAGE = 40


def get_filters():
    return {
        "origins": [{"key": k, "label": v[1]} for k, v in ORIGINS.items()],
        "genres": [{"id": gid, "name": name} for gid, name in GENRES],
        "countries": list(COUNTRIES),
        "years": list(YEARS),
        "sorts": [{"key": k, "label": v[1]} for k, v in SORTS.items()],
    }


def _fetch_catalog_list(origin, country, genre, year, sort,
                        fhd=False, hd=False, subs=False):
    """One full filtered list from the site's own filter endpoint.

    Quality flags (0.4.9): the home-page checkboxes data-filter
    fhd/hd/sub map to POST fields filter[fhd]/filter[hd]/filter[sub]
    — verified empirically from the service container 2026-12-30:
    base count 34270, filter[fhd]=1 -> 2430 (the home counter for
    FullHD exactly), filter[hd]=1 -> 10295, filter[sub]=1 -> 2877."""
    form = [("filter[only]", ORIGINS[origin][0])]
    if country:
        form.append(("filter[quotC][]", country))
    if genre:
        form.append(("filter[quotG][]", str(genre)))
    if year:
        form.append(("filter[quotY][]", str(year)))
    if fhd:
        form.append(("filter[fhd]", "1"))
    if hd:
        form.append(("filter[hd]", "1"))
    if subs:
        form.append(("filter[sub]", "1"))
    form.append(("filter[sortTo][]", SORTS[sort][0]))
    data = urllib.parse.urlencode(form).encode()
    req = urllib.request.Request(BASE + "/index.php", data=data)
    req.add_header("Referer", BASE + "/")
    with _FETCH_LOCK:
        resp = _opener.open(req, timeout=CATALOG_POST_TIMEOUT)
    with resp:
        html = resp.read().decode("utf-8", "replace")
    out, seen = [], set()
    for pid, href, title in re.findall(
            r'<a data-id="(\d+)" href="(/serial-[^"]+\.html)"[^>]*>\s*([^<]+?)\s*</a>',
            html, re.S):
        pid = int(pid)
        if pid in seen:
            continue
        seen.add(pid)
        out.append({
            "page_id": pid,
            "title": _unescape(title.strip()),
            "url": BASE + href,
            "poster": "https://cdn.svstat.net/oblojka/%d.jpg" % pid,
        })
    return out


def get_catalog(origin="all", country=None, genre=None, year=None,
                sort="added", page=1, fhd=False, hd=False, subs=False):
    if origin not in ORIGINS:
        raise ValueError("bad_origin")
    if sort not in SORTS:
        raise ValueError("bad_sort")
    if country and country not in COUNTRIES:
        raise ValueError("bad_country")
    if genre:
        try:
            genre = int(genre)
        except (TypeError, ValueError):
            raise ValueError("bad_genre")
        if genre not in dict(GENRES):
            raise ValueError("bad_genre")
    if year:
        try:
            year = int(year)
        except (TypeError, ValueError):
            raise ValueError("bad_year")
    qkey = "".join(c for c, on in (("f", fhd), ("h", hd), ("s", subs)) if on)
    key = "catalog_%s_%s_%s_%s_%s_%s.json" % (
        origin, country or "-", genre or "-", year or "-", sort,
        qkey or "-")
    items = cached(key, CACHE_TTL, lambda: _fetch_catalog_list(
        origin, country, genre, year, sort, fhd, hd, subs))
    total = len(items)
    pages = max(1, (total + CATALOG_PER_PAGE - 1) // CATALOG_PER_PAGE)
    try:
        page = int(page)
    except (TypeError, ValueError):
        page = 1
    page = min(max(1, page), pages)
    lo = (page - 1) * CATALOG_PER_PAGE
    return {
        "total": total, "page": page, "pages": pages,
        "per_page": CATALOG_PER_PAGE,
        "origin": origin, "country": country, "genre": genre,
        "year": year, "sort": sort,
        "fhd": bool(fhd), "hd": bool(hd), "subs": bool(subs),
        "items": [_with_meta(item) for item in items[lo:lo + CATALOG_PER_PAGE]],
    }


# ----------------------------------------------------------------- serial
def _decode_playerjs_files(field):
    """Decode the `file` obfuscation the site's own Playerjs uses and
    return the LIST of source URLs it carries.

    '#2' prefix, then base64 chunks separated by '//'; chunks that decode
    to 'ololo' are decoys. Concatenated real chunks base64-decode to the
    direct file URL(s). Verified live 2026-12-29.

    Playerjs failover syntax: one field can carry several sources joined
    by " or " ("<primary> or <mirror>"); the browser player tries them
    in order. Returning the concatenation as one URL (the old behaviour)
    yields a malformed URI containing spaces -- the TV player died with
    media_error what=1 extra=-2147483648 (verified live 2026-12-29 on
    "Svyashennaya dragotcennost" ep.1 FullHD under a Premium session:
    "https://data-fhd.11cdn.org/...mp4 or //data11-cdn.11cdn.org/...mp4").
    """
    if not field:
        return []
    if not field.startswith("#2"):
        decoded = field  # plain URL(s) already
    else:
        cleaned = field[2:].replace("//", "").replace("b2xvbG8=", "")
        try:
            decoded = base64.b64decode(cleaned).decode("utf-8", "replace")
        except Exception:
            return []
    out = []
    for part in decoded.split(" or "):
        part = part.strip()
        if part:
            out.append(_abs_url(part))
    return out


def _decode_playerjs_file(field):
    """First source URL of the field (display/back-compat)."""
    files = _decode_playerjs_files(field)
    return files[0] if files else None


def _abs_url(u):
    """The decoded URL is protocol-relative ("//cdn…/file.mp4"): the site's
    Playerjs resolves it against the page scheme in a browser, but a raw
    schemeless URI is unplayable for the TV's MediaPlayer (media_error
    what=1 extra=0, verified live 2026-12-29). Make it absolute."""
    if not u:
        return u
    u = u.strip()
    if u.startswith("//"):
        return "https:" + u
    if u.startswith("/"):
        return BASE + u
    return u


def _clean_serial_title(raw):
    """The site's <h1> is a page title, not the serial's name:
    'Сериал Истребители (2026)/Истребители онлайн' (older pages:
    'Сериал Истребители онлайн'). The clean title -- the one catalog
    and search tiles show -- is the part before '/', without the
    'Сериал ' prefix and the ' онлайн' suffix (verified live
    2026-12-30 on serial-50455 and serial-9710)."""
    t = re.sub(r"\s+", " ", (raw or "")).strip()
    if t.startswith("Сериал "):
        t = t[len("Сериал "):]
    if "/" in t:
        t = t.split("/", 1)[0]
    if t.endswith(" онлайн"):
        t = t[:-len(" онлайн")]
    return t.strip()


def _parse_serial_info(html):
    """Info block of a season page (verified live 2026-12-30 on
    serial-51864). Only fields actually parsed appear in the result."""
    info = {}
    am = re.search(
        r'<div[^>]*class="[^"]*pgs-sinfo-actor[^"]*"[^>]*>(.*?)</div>',
        html, re.S)
    if am:
        actors, seen = [], set()
        for raw in re.findall(r"<a[^>]*>(.*?)</a>", am.group(1), re.S):
            name = re.sub(r"<[^>]+>", "", raw).strip()
            if name and name not in seen:
                seen.add(name)
                actors.append(name)
        if actors:
            info["actors"] = actors
    dm = re.search(r"Режиссер:\s*<span[^>]*>(.*?)</span>", html, re.S)
    if dm:
        director = re.sub(r"<[^>]+>", "", dm.group(1))
        director = re.sub(r"\s*,\s*", ", ", re.sub(r"\s+", " ", director)).strip(" ,")
        if director:
            info["director"] = director
    agem = re.search(r"Ограничение:\s*<span[^>]*>(.*?)</span>", html, re.S)
    if agem:
        age = re.sub(r"<[^>]+>", "", agem.group(1)).strip()
        if age:
            info["age_limit"] = age
    for block in re.findall(
            r'<div class="pgs-sinfo_list rating">(.*?)</div>', html, re.S):
        rm = re.search(
            r"(IMDB|IMDb|КиноПоиск|Кинопоиск)\s*:\s*<span[^>]*>\s*([\d.,]+)\s*</span>",
            block)
        if not rm:
            continue
        is_imdb = rm.group(1).lower().startswith("imdb")
        field = "imdb" if is_imdb else "kinopoisk"
        try:
            info[field] = float(rm.group(2).replace(",", "."))
        except ValueError:
            pass
        vm = re.search(
            r'<i[^>]*title="Количество голосов"[^>]*>\s*([\d\s]+?)\s*</i>',
            block)
        if vm:
            digits = re.sub(r"\D", "", vm.group(1))
            if digits:
                info[field + "_votes"] = _format_votes(int(digits))
    return info


def _parse_season_pages(html):
    """The season switcher of a season page: <div class="pgs-seaslist">
    holds a tabs-result list with one anchor per season OF THE SAME
    serial («Сериал Невский 1 сезон», «... 2 сезон», ...; the current
    season's anchor additionally carries a <span> with the air date).
    Verified live 2026-12-30 on serial-50601 (Невский, 8 seasons:
    page ids 13464, 16964, 21510, 25049, 32012, 35997, 41848, 50601).
    Only anchors inside that block are read -- the page links other
    serials elsewhere (recommendations) and those are not seasons.
    The season number is the LAST «N сезон» of the anchor text (the
    serial's own name may contain the word too). Returns a list of
    {season, page_id, url} sorted by season, [] when the block is
    absent (single-season serials have no switcher)."""
    i = html.find("pgs-seaslist")
    if i < 0:
        return []
    seg = html[i:]
    j = seg.find("tabs-result")
    if j < 0:
        return []
    seg = seg[j:]
    end = seg.find("</ul>")
    if end >= 0:
        seg = seg[:end]
    out = []
    seen = set()
    for m in re.finditer(
            r'<a href="(/serial-(\d+)-[^"]+\.html)"[^>]*>(.*?)</a>',
            seg, re.S):
        text = re.sub(r"<[^>]+>", " ", m.group(3))
        nums = re.findall(r"(\d+)\s*сезон", text)
        if not nums:
            continue
        season = int(nums[-1])
        if season in seen:
            continue
        seen.add(season)
        out.append({"season": season, "page_id": int(m.group(2)),
                    "url": BASE + m.group(1)})
    out.sort(key=lambda s: s["season"])
    return out


def _fetch_serial(url, only_translation=None, first_only=False):
    def produce():
        html = fetch(url)
        title_m = re.search(r"<h1[^>]*>(.*?)</h1>", html, re.S)
        title = _clean_serial_title(
            re.sub(r"<[^>]+>", "", title_m.group(1)) if title_m else "")
        season_id = re.search(r'data-id-season="(\d+)"', html)
        serial_id = re.search(r'data-id-serial="(\d+)"', html)
        poster_m = re.search(r'pgs-sinfo-img[^>]*>.*?url\(([^)]+)\)', html, re.S) or \
            re.search(r'<img[^>]+src="(//cdn\.svstat\.net/[^"]*poster[^"]*)"', html)
        poster = poster_m.group(1) if poster_m else None
        if poster and poster.startswith("//"):
            poster = "https:" + poster
        if not poster and season_id:
            # Season pages carry no poster block the parser can read
            # (verified live 2026-12-30 on serial-50455: no sinfo img,
            # poster came back null and the TV showed whatever its
            # cache held). The canonical poster is the one the site
            # itself keys by the season page id -- the catalog/search
            # tiles and the serialinfo tooltip all use
            # oblojka/<season_id>.jpg.
            poster = "https://cdn.svstat.net/oblojka/%s.jpg" % season_id.group(1)
        # translations: var pl = {'0': "/playls2/...", '1': ...}
        pl = {}
        pm = re.search(r"var pl = \{(.*?)\};", html, re.S)
        if pm:
            for k, v in re.findall(r"'(\d+)':\s*\"([^\"]+)\"", pm.group(1)):
                pl[k] = v
        # translation labels, when present in the page (tab names)
        labels = re.findall(r'data-translate="(\d+)"[^>]*>([^<]+)<', html)
        label_map = {k: v.strip() for k, v in labels}
        # Which playlists to fetch (0.5.0): the card needs them all;
        # a play resolve needs ONE — the named translation, or, when
        # the caller named none and will take the first anyway
        # (get_play), only the first. Before this, a translation-less
        # resolve downloaded every voice's playlist (Qwen audit #10,
        # the cheap half): N extra fetches inside the resolve budget.
        keys = sorted(pl, key=lambda x: int(x))
        if only_translation is not None:
            wanted = str(only_translation)
        elif first_only and keys:
            wanted = str(keys[0])
        else:
            wanted = None
        translations = []
        for key in keys:
            episodes = []
            if wanted is None or str(key) == wanted:
                plist_url = BASE + pl[key]
                raw = fetch(plist_url, referer=url)
                for ep in json.loads(raw):
                    episodes.append({
                        "id": ep.get("id"),
                        "title": re.sub(r"<[^>]+>", " ", ep.get("title", "")).strip(),
                        "file": _decode_playerjs_file(ep.get("file", "")),
                        "files": _decode_playerjs_files(ep.get("file", "")),
                        "subtitle": ep.get("subtitle") or None,
                    })
            tr = {"key": key, "episodes": episodes}
            if label_map.get(key):
                # No explicit JSON null: Android's org.json optString
                # renders it as the literal string "null", which the
                # client showed as a translation chip (0.4.3, live).
                tr["label"] = label_map[key]
            translations.append(tr)
        result = {
            "title": title,
            "url": url,
            "season_id": int(season_id.group(1)) if season_id else None,
            "serial_id": int(serial_id.group(1)) if serial_id else None,
            "poster": poster,
            "session": session_state(),
            "translations": translations,
        }
        # Season switcher (0.4.8): every season page of this serial,
        # so the card can offer a season choice; season_number marks
        # THIS page's season when the block names it (matched by the
        # page's own season id).
        season_pages = _parse_season_pages(html)
        if season_pages:
            result["season_pages"] = season_pages
            if season_id:
                sid = int(season_id.group(1))
                for p in season_pages:
                    if p["page_id"] == sid:
                        result["season_number"] = p["season"]
                        break
        result.update(_parse_serial_info(html))
        return result
    return produce()


def get_serial_by_url(url):
    normalized = re.sub(r"/+$", "", (url or "").split("#", 1)[0].split("?", 1)[0])
    return cached("serial|" + normalized, CACHE_TTL,
                  lambda: _fetch_serial(normalized))


# ------------------------------------------------------------------- card
def get_card(url=None, page_id=None):
    """Full detail card: the /api/serial card for the season page at
    `url`, with the serialinfo meta block spread flat on top (each
    field only when actually obtained). page_id defaults to the id
    parsed out of the url."""
    if not url:
        raise ValueError("url_required")
    url_page_id = _page_id_from_url(url)
    if url_page_id is not None:
        page_id = url_page_id  # the URL wins over a passed page_id
    elif page_id is None or page_id == "":
        page_id = None
    else:
        try:
            page_id = int(page_id)
        except (TypeError, ValueError):
            raise ValueError("bad_page_id")
    card = dict(get_serial_by_url(url))
    if page_id is not None:
        card["page_id"] = page_id
        for k, v in _meta_for_card(page_id).items():
            if card.get(k) is None:
                card[k] = v
        if not card.get("poster"):
            # Safety net (same canonical URL _fetch_serial derives):
            # the details screen must get the very poster the tiles
            # show, never an empty field for the client to guess at.
            card["poster"] = "https://cdn.svstat.net/oblojka/%d.jpg" % page_id
    return card


def get_cardmeta(ids):
    """{page_id: meta} from the READY cache only (description stripped);
    ids without a ready entry go to the background enricher."""
    ids = list(ids or [])[:CATALOG_PER_PAGE]
    items = {}
    for page_id, meta in _enricher.cached_map(ids).items():
        items[page_id] = {k: v for k, v in meta.items() if k != "description"}
    _enricher.enqueue([pid for pid in ids if pid not in items])
    return items


_plain_opener = urllib.request.build_opener()
_plain_opener.addheaders = [("User-Agent", UA)]


def _probe_ok(url, timeout=6):
    """Mimic the TV: a plain cookie-less Range request. Some seasonvar
    CDN hosts are unreachable from some networks (data-fhd.11cdn.org
    hangs the TCP connect from rs8000 yet answers 200 from a6,
    verified 2026-12-29) -- Playerjs fails over to the next source
    in that case; get_play does the same."""
    try:
        req = urllib.request.Request(url, headers={"Range": "bytes=0-0"})
        with _plain_opener.open(req, timeout=timeout) as r:
            return r.status in (200, 206)
    except Exception:
        return False


def get_play(url, translation=None, episode=None):
    """Resolve one episode's direct file URL FRESH (never from cache):
    the site's secureMark rotates per visit, so a cached playlist is
    dead by the time the owner presses Play. Returns the same decoded
    mp4 URL the site's own Playerjs would play in this session."""
    card = _fetch_serial(url, only_translation=translation,
                         first_only=translation is None)
    translations = card.get("translations") or []
    if not translations:
        raise ValueError("no_translations")
    chosen = None
    if translation is not None:
        for tr in translations:
            if str(tr.get("key")) == str(translation):
                chosen = tr
                break
        if chosen is None:
            raise ValueError("unknown_translation")
    if chosen is None:
        chosen = translations[0]
    episodes = chosen.get("episodes") or []
    if not episodes:
        raise ValueError("no_episodes")
    ep = None
    if episode is not None:
        for cand in episodes:
            if cand.get("id") is not None and str(cand.get("id")) == str(episode):
                ep = cand
                break
        if ep is None:
            try:
                idx = int(episode)
                if 1 <= idx <= len(episodes):
                    ep = episodes[idx - 1]
            except (TypeError, ValueError):
                ep = None
        if ep is None:
            raise ValueError("unknown_episode")
    if ep is None:
        ep = episodes[0]
    candidates = ep.get("files") or ([ep["file"]] if ep.get("file") else [])
    if not candidates:
        raise ValueError("episode_file_unresolved")
    file_chosen, file_idx = candidates[0], 0
    if len(candidates) > 1:
        for i, cand in enumerate(candidates):
            if _probe_ok(cand):
                file_chosen, file_idx = cand, i
                break
    # Position of the chosen episode (0.4.6): the relay composes the
    # player's resume key and next-episode queue from these two
    # numbers; without them "next" could only be guessed.
    ep_index = 0
    for i, cand in enumerate(episodes):
        if cand is ep:
            ep_index = i + 1
            break
    return {
        "url": url,
        "file": file_chosen,
        "source_count": len(candidates),
        "source_chosen": file_idx,
        "episode_index": ep_index,
        "episodes_total": len(episodes),
        "title": ep.get("title"),
        "subtitle": ep.get("subtitle"),
        "episode_id": ep.get("id"),
        "translation": chosen.get("key"),
        "translation_label": chosen.get("label"),
        "serial_title": card.get("title"),
        # Season position (0.4.9): the relay distinguishes a season
        # finale from the series finale for the player's end panel;
        # without these the panel claimed "last episode" at every
        # season boundary.
        "season_number": card.get("season_number"),
        "seasons_total": (len(card.get("season_pages") or [])
                          if card.get("season_pages") else None),
        "session": session_state(),
    }


def get_resume():
    """Account lists from /resume ("Хочу посмотреть" / "Посмотрел" /
    history). Requires the account session — this, not quality, is what
    the login buys the module (verified live 2026-12-29: /resume works
    on Vol's account and holds his lists). Parser verified against the
    live logged-in page 2026-12-29: entries are .pgs-marks-el blocks —
    an <a href="/serial-….html#rewind=…"> wrapping a poster, with the
    title in .pgs-marks-name and progress in .pgs-marks-current
    ("11 из 12"). The previous plain-anchor regex matched nothing on
    this markup and returned an empty list."""
    if not _logged_in:
        raise PermissionError("session_required")
    def produce():
        html = fetch(BASE + "/resume")
        out, seen = [], set()
        for block in html.split("pgs-marks-el")[1:]:
            block = block[:1800]
            hm = re.search(r'href="(/serial-\d+-[^"#]+?\.html)[#"]', block)
            nm = re.search(r'pgs-marks-name"[^>]*>([^<]+)<', block)
            if not hm or not nm:
                continue
            url = BASE + hm.group(1).strip()
            if url in seen:
                continue
            seen.add(url)
            item = {"title": nm.group(1).strip(), "url": url}
            # The site encodes the resume point in the entry href
            # (#rewind=<seconds>); the old regex cut the fragment
            # off and the position was lost (0.4.9).
            rw = re.search(r"#rewind=(\d+)", block)
            if rw:
                item["rewind_seconds"] = int(rw.group(1))
            cm = re.search(r'pgs-marks-current"[^>]*>(.*?)</div>', block, re.S)
            if cm:
                item["progress"] = re.sub(
                    r"\s+", " ", re.sub(r"<[^>]+>", "", cm.group(1))).strip()
            out.append(item)
        return {"items": out, "session": session_state()}
    return cached("resume.json", 60, produce)


# -------------------------------------------------------------------- API
class Handler(BaseHTTPRequestHandler):
    def _json(self, obj, code=200):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        try:
            u = urllib.parse.urlparse(self.path)
            qs = urllib.parse.parse_qs(u.query)
            if u.path == "/api/updates":
                self._json({"ok": True, "items": get_updates()})
            elif u.path == "/api/filters":
                self._json({"ok": True, "filters": get_filters()})
            elif u.path == "/api/catalog":
                cat = get_catalog(
                    origin=(qs.get("origin") or ["all"])[0],
                    country=(qs.get("country") or [None])[0],
                    genre=(qs.get("genre") or [None])[0],
                    year=(qs.get("year") or [None])[0],
                    sort=(qs.get("sort") or ["added"])[0],
                    page=(qs.get("page") or ["1"])[0],
                    fhd=(qs.get("fhd") or [""])[0] == "1",
                    hd=(qs.get("hd") or [""])[0] == "1",
                    subs=(qs.get("subs") or [""])[0] == "1")
                self._json({"ok": True, "catalog": cat})
            elif u.path == "/api/top":
                period = (qs.get("period") or ["day"])[0]
                quality = (qs.get("quality") or [None])[0]
                self._json({"ok": True, "period": period,
                            "quality": quality,
                            "items": get_top(period, quality)})
            elif u.path == "/api/soon":
                self._json({"ok": True, "items": get_soon()})
            elif u.path == "/api/search":
                q = (qs.get("q") or [""])[0]
                if not q:
                    return self._json({"ok": False, "error": "q_required"}, 400)
                self._json({"ok": True, "items": get_search(q)})
            elif u.path == "/api/cardmeta":
                ids = []
                for part in ((qs.get("ids") or [""])[0]).split(","):
                    try:
                        ids.append(int(part))
                    except ValueError:
                        pass
                self._json({"ok": True, "items": get_cardmeta(ids)})
            elif u.path == "/api/card":
                url = (qs.get("url") or [""])[0]
                if not url:
                    return self._json({"ok": False, "error": "url_required"}, 400)
                if not url.startswith(BASE + "/serial-"):
                    return self._json({"ok": False, "error": "bad_url"}, 400)
                self._json({"ok": True, "card": get_card(
                    url, (qs.get("page_id") or [None])[0])})
            elif u.path == "/api/serial":
                url = (qs.get("url") or [""])[0]
                if not url.startswith(BASE + "/serial-"):
                    return self._json({"ok": False, "error": "bad_url"}, 400)
                self._json({"ok": True, "serial": get_serial_by_url(url)})
            elif u.path == "/api/play":
                url = (qs.get("url") or [""])[0]
                if not url.startswith(BASE + "/serial-"):
                    return self._json({"ok": False, "error": "bad_url"}, 400)
                self._json({"ok": True, "play": get_play(
                    url, (qs.get("translation") or [None])[0],
                    (qs.get("episode") or [None])[0])})
            elif u.path == "/api/resume":
                if not _logged_in:
                    return self._json({"ok": False, "error": "session_required"}, 403)
                self._json({"ok": True, "resume": get_resume()})
            elif u.path == "/api/health":
                out = {"ok": True, "session": session_state()}
                if _premium_until:
                    out["premium_until"] = _premium_until
                self._json(out)
            else:
                self._json({"ok": False, "error": "not_found"}, 404)
        except Exception as e:  # honest error surface, no silent stubs
            self._json({"ok": False, "error": type(e).__name__ + ": " + str(e)}, 502)

    def log_message(self, *a):
        pass


def main():
    login()  # no-op without env credentials (prototype = guest session)
    if len(sys.argv) > 1 and sys.argv[1] == "demo":
        mode = sys.argv[2] if len(sys.argv) > 2 else "updates"
        if mode == "updates":
            print(json.dumps(get_updates(8), ensure_ascii=False, indent=1))
        elif mode == "search":
            print(json.dumps(get_search(sys.argv[3]), ensure_ascii=False, indent=1))
        elif mode == "catalog":
            kw = json.loads(sys.argv[3]) if len(sys.argv) > 3 else {}
            cat = get_catalog(**kw)
            cat["items"] = cat["items"][:5]
            print(json.dumps(cat, ensure_ascii=False, indent=1))
        elif mode == "filters":
            print(json.dumps(get_filters(), ensure_ascii=False, indent=1))
        elif mode == "serial":
            card = get_serial_by_url(sys.argv[3])
            # demo print: keep stream URLs truncated — they are session links
            for tr in card["translations"]:
                for ep in tr["episodes"]:
                    if ep["file"]:
                        ep["file"] = ep["file"][:60] + "…"
            print(json.dumps(card, ensure_ascii=False, indent=1))
        return
    port = int(os.environ.get("SEASONVAR_PORT", "8891"))
    host = os.environ.get("SEASONVAR_HOST", "127.0.0.1")
    ThreadingHTTPServer((host, port), Handler).serve_forever()


if __name__ == "__main__":
    main()
