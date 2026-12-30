"""Unit tests for seasonvar_meta: parser, MetaCache, Enricher.

Covers the /api/cardmeta mechanics: ready-cache hit, cache miss with
background enrichment, and the negative entry (a serial whose tooltip
has no ratings is cached as {} and not refetched). Stdlib only.
"""
import tempfile
import time
import unittest
from pathlib import Path

from seasonvar_meta import Enricher, MetaCache, parse_serialinfo

TOOLTIP_FULL = """<div class="serialinfo">
<p>Описание сериала одной строкой.</p>
<p>Оригинал: The Example</p>
<p>Жанр: драма, детектив</p>
<p>Страна: США</p>
<p>Вышел: 2021</p>
<p>IMDB: 7.30</p>
<p>КиноПоиск: 7.4</p>
</div>"""

TOOLTIP_NO_RATINGS = """<div class="serialinfo">
<p>Оригинал: No Ratings Show</p>
<p>Жанр: комедия</p>
<p>Страна: Россия</p>
<p>Вышел: 2024</p>
</div>"""


class ParseTest(unittest.TestCase):
    def test_full_tooltip(self):
        meta = parse_serialinfo(TOOLTIP_FULL)
        self.assertEqual(meta["imdb"], 7.3)
        self.assertEqual(meta["kinopoisk"], 7.4)
        self.assertEqual(meta["title_en"], "The Example")
        self.assertEqual(meta["genres"], ["драма", "детектив"])
        self.assertEqual(meta["country"], "США")
        self.assertEqual(meta["year"], 2021)
        self.assertIn("описание", meta["description"].lower())

    def test_no_ratings_fields_absent_not_zero(self):
        meta = parse_serialinfo(TOOLTIP_NO_RATINGS)
        self.assertNotIn("imdb", meta)
        self.assertNotIn("kinopoisk", meta)
        self.assertEqual(meta["year"], 2024)


class CardmetaFlowTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.cache = MetaCache(self.dir, ttl=3600)
        self.fetched = []

        def fetch(page_id):
            self.fetched.append(page_id)
            return TOOLTIP_FULL if page_id == 1 else TOOLTIP_NO_RATINGS

        self.enricher = Enricher(self.cache, fetch, pause=0)

    def test_miss_then_hit_and_negative_entry(self):
        # Cold cache: cardmeta returns nothing ready, enqueues the rest.
        self.assertEqual(self.enricher.cached_map([1, 2]), {})
        self.enricher.enqueue([1, 2])
        deadline = time.time() + 10
        while time.time() < deadline:
            ready = self.enricher.cached_map([1, 2])
            if len(ready) == 2:
                break
            time.sleep(0.05)
        ready = self.enricher.cached_map([1, 2])
        self.assertEqual(ready[1]["imdb"], 7.3)
        self.assertEqual(ready[1]["kinopoisk"], 7.4)
        # Negative entry: id 2 is cached (as a dict without ratings),
        # so it counts as ready and is not refetched.
        self.assertIn(2, ready)
        self.assertNotIn("imdb", ready[2])
        self.assertFalse(self.cache.needs(2))
        self.assertEqual(sorted(self.fetched), [1, 2])
        # Files on disk follow the cardmeta_<id>.json convention.
        self.assertTrue(Path(self.dir, "cardmeta_1.json").exists())
        self.assertTrue(Path(self.dir, "cardmeta_2.json").exists())

    def test_expired_entry_is_a_miss(self):
        cache = MetaCache(self.dir, ttl=-1)
        cache.put(9, {"imdb": 8.0})
        self.assertIsNone(cache.get(9))
        self.assertTrue(cache.needs(9))


if __name__ == "__main__":
    unittest.main()
