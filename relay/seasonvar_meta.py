"""SeasonVar serialinfo meta block: parser, file cache, background enricher.

Only fields actually present in the source appear in a meta dict;
an absent field is absent from the dict, never a placeholder.
"""
import html as _html
import json
import re
import threading
import time
from collections import deque
from pathlib import Path

TTL = 7 * 24 * 3600

_LABELS = [
    "Оригинал", "Альтернативное название", "Жанр", "Страна",
    "Вышел", "IMDB", "IMDb", "КиноПоиск", "Кинопоиск",
    "В ролях", "Режиссер", "Режиссёр", "Ограничение", "Сезонов",
]
_LABEL_ALT = "|".join(re.escape(x) for x in _LABELS)
_BLOCK_RE = re.compile(
    r"</?(?:p|div|br|li|tr|table|ul|ol|h[1-6]|section|article)[^>]*>",
    re.IGNORECASE)
_TAG_RE = re.compile(r"<[^>]+>")
_SCRIPT_RE = re.compile(r"<(script|style)\b.*?</\1>", re.IGNORECASE | re.DOTALL)


def _to_text(raw):
    text = _SCRIPT_RE.sub("\n", raw or "")
    text = _BLOCK_RE.sub("\n", text)
    text = _TAG_RE.sub(" ", text)
    return _html.unescape(text).replace("\xa0", " ")


def _clean(value):
    return re.sub(r"[ \t]+", " ", value).strip(" \t\r\n")


def _field(text, label):
    m = re.search(
        r"(?:%s)\s*:\s*(.*?)(?=\n[^\n:]*?(?:%s)\s*:|\n\s*\n|(?:%s)\s*:|$)"
        % (re.escape(label), _LABEL_ALT, _LABEL_ALT),
        text, re.IGNORECASE | re.DOTALL)
    if not m:
        return None
    value = _clean(m.group(1).split("\n")[0])
    return value or None


def _rating(value):
    m = value and re.search(r"\d+(?:[.,]\d+)?", value)
    return float(m.group(0).replace(",", ".")) if m else None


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


def _votes(value):
    """Vote count from a rating string: '7.20 (25 000)' or
    '7.20, 25 000 голосов' -> formatted votes string, or None."""
    if not value:
        return None
    m = re.search(r"\(\s*([\d][\d\s]*?)\s*\)", value)
    if not m:
        m = re.search(r",\s*([\d][\d\s]*?)\s*(?:голос\w*|оцен\w*)\b", value)
    if not m:
        return None
    digits = re.sub(r"\D", "", m.group(1))
    return _format_votes(int(digits)) if digits else None


def parse_serialinfo(html):
    """Parse the /serialinfo/<id>/ tooltip HTML into a meta dict."""
    text = _to_text(html)
    meta = {}

    first_label = re.search(r"(?:%s)\s*:" % _LABEL_ALT, text, re.IGNORECASE)
    head = text[:first_label.start()] if first_label else text
    for block in re.split(r"\n+", head):
        block = _clean(block)
        if block:
            meta["description"] = block
            break

    title_en = _field(text, "Оригинал")
    if title_en:
        meta["title_en"] = title_en

    genres = _field(text, "Жанр")
    if genres:
        items = [_clean(g) for g in genres.split(",")]
        items = [g for g in items if g]
        if items:
            meta["genres"] = items

    country = _field(text, "Страна")
    if country:
        meta["country"] = country

    year = _field(text, "Вышел")
    m = year and re.search(r"\d{4}", year)
    if m:
        meta["year"] = int(m.group(0))

    imdb_raw = _field(text, "IMDB")
    imdb = _rating(imdb_raw)
    if imdb is not None:
        meta["imdb"] = imdb
    imdb_votes = _votes(imdb_raw)
    if imdb_votes:
        meta["imdb_votes"] = imdb_votes

    kinopoisk_raw = _field(text, "КиноПоиск")
    kinopoisk = _rating(kinopoisk_raw)
    if kinopoisk is not None:
        meta["kinopoisk"] = kinopoisk
    kinopoisk_votes = _votes(kinopoisk_raw)
    if kinopoisk_votes:
        meta["kinopoisk_votes"] = kinopoisk_votes

    actors = _field(text, "В ролях")
    if actors:
        items = [_clean(a) for a in actors.split(",")]
        items = [a for a in items if a]
        if items:
            meta["actors"] = items

    director = _field(text, "Режиссер") or _field(text, "Режиссёр")
    if director:
        meta["director"] = director

    age_limit = _field(text, "Ограничение")
    if age_limit:
        meta["age_limit"] = age_limit

    seasons = _field(text, "Сезонов")
    m = seasons and re.search(r"\d+", seasons)
    if m:
        meta["seasons"] = int(m.group(0))

    return meta


class MetaCache:
    """File cache: one cardmeta_<page_id>.json per serial, TTL 7 days.

    A fetched-but-empty meta ({}) is cached too (negative entry), so a
    serial without ratings is not refetched until the TTL expires.
    """

    def __init__(self, cache_dir, ttl=TTL):
        self.dir = Path(cache_dir)
        self.ttl = ttl

    def _path(self, page_id):
        return self.dir / ("cardmeta_%s.json" % page_id)

    def get(self, page_id):
        """Return the ready unexpired meta dict, or None. No network."""
        path = self._path(page_id)
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None
        if not isinstance(data, dict):
            return None
        fetched = data.get("meta_fetched_at")
        if not isinstance(fetched, (int, float)):
            try:
                fetched = path.stat().st_mtime
            except OSError:
                return None
        if time.time() - fetched > self.ttl:
            return None
        return {k: v for k, v in data.items() if k != "meta_fetched_at"}

    def put(self, page_id, meta):
        self.dir.mkdir(parents=True, exist_ok=True)
        data = dict(meta or {})
        data["meta_fetched_at"] = int(time.time())
        path = self._path(page_id)
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False),
                       encoding="utf-8")
        tmp.replace(path)

    def needs(self, page_id):
        return self.get(page_id) is None


class Enricher:
    """Background enrichment queue: one daemon thread, one fetch at a
    time, a pause between fetches. A fetch error stops the queue until
    the next enqueue() resumes it.

    fetch_fn(page_id) returns tooltip HTML (parsed here) or a meta dict.
    """

    def __init__(self, cache, fetch_fn, pause=2.0):
        self.cache = cache
        self.fetch_fn = fetch_fn
        self.pause = pause
        self._queue = deque()
        self._queued = set()
        self._lock = threading.Lock()
        self._thread = None
        self._stopped = False

    def enqueue(self, ids):
        with self._lock:
            self._stopped = False
            for page_id in ids or []:
                if page_id not in self._queued and self.cache.needs(page_id):
                    self._queue.append(page_id)
                    self._queued.add(page_id)
            if self._queue and self._thread is None:
                self._thread = threading.Thread(
                    target=self._run, name="seasonvar-enricher", daemon=True)
                self._thread.start()

    def cached_map(self, ids):
        """Return {page_id: meta} for ids already in the ready cache."""
        result = {}
        for page_id in ids or []:
            meta = self.cache.get(page_id)
            if meta is not None:
                result[page_id] = meta
        return result

    def _run(self):
        while True:
            with self._lock:
                if self._stopped or not self._queue:
                    self._thread = None
                    return
                page_id = self._queue.popleft()
                self._queued.discard(page_id)
            try:
                raw = self.fetch_fn(page_id)
                if isinstance(raw, dict):
                    meta = raw
                elif isinstance(raw, str):
                    meta = parse_serialinfo(raw)
                else:
                    raise ValueError("fetch_fn returned %r" % type(raw))
                self.cache.put(page_id, meta)
            except Exception:
                with self._lock:
                    self._stopped = True
                    self._thread = None
                return
            with self._lock:
                more = bool(self._queue)
            if more and self.pause > 0:
                time.sleep(self.pause)
