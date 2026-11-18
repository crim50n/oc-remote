"""Offline contract/generator tests: no server binding, device or dependencies."""
import unittest

from scroll_fixture import Fixture, IMAGE_URI, SCENARIOS, SESSION_ID, TAIL, dataset, encoded, page


class ScrollFixtureTest(unittest.TestCase):
    def test_all_scenarios_are_bounded_repeatable_and_have_tail(self):
        for name, (sessions, messages, _) in SCENARIOS.items():
            with self.subTest(name=name):
                first = dataset(name)
                self.assertEqual(first, dataset(name))
                self.assertEqual(sessions, len(first[0]))
                self.assertEqual(messages, len(first[1]))
                self.assertIn(TAIL, first[1][-1]["content"][0]["text"])
                self.assertLess(len(encoded(first)), 8 * 1024 * 1024)

    def test_session_pagination_has_no_duplicates_or_gaps(self):
        fixture = Fixture()
        fixture.reset("sessions_long")
        query, ids = {}, []
        while True:
            result = fixture.read("/api/session", query)
            ids += [item["id"] for item in result["data"]]
            if "cursor" not in result:
                break
            query = {"cursor": [result["cursor"]["next"]]}
        self.assertEqual(1000, len(set(ids)))
        self.assertEqual([s["id"] for s in fixture.sessions], ids)
        self.assertEqual({"data": []}, fixture.read("/api/session", {"parentID": [SESSION_ID]}))

    def test_history_pages_descend_and_record_delivery(self):
        fixture = Fixture()
        fixture.reset("chat_long_mixed")
        query, ids = {"limit": ["50"]}, []
        while True:
            result = fixture.read(f"/api/session/{SESSION_ID}/message", query)
            ids += [item["id"] for item in result["data"]]
            if "cursor" not in result:
                break
            query["cursor"] = [result["cursor"]["next"]]
        self.assertEqual(list(reversed([m["id"] for m in fixture.messages])), ids)
        self.assertEqual(200, fixture.status()["historyDelivered"])

    def test_reset_isolation_and_unsupported_routes(self):
        fixture = Fixture()
        fixture.read("/not-a-real-route", {})
        self.assertTrue(fixture.status()["unknown"])
        previous = fixture.generation
        fixture.reset("chat_short_text")
        self.assertGreater(fixture.generation, previous)
        self.assertEqual({}, fixture.status()["unknown"])
        self.assertEqual(0, fixture.status()["historyDelivered"])
        self.assertIsNone(fixture.read("/api/session/real-user-id", {}))

    def test_invalid_pages_fail_closed(self):
        for query in ({"limit": ["0"]}, {"limit": ["201"]}, {"cursor": ["-1"]}, {"cursor": ["99"]}):
            with self.assertRaises(ValueError):
                page([1, 2], query)

    def test_media_is_self_contained_and_mixed_only(self):
        self.assertTrue(IMAGE_URI.startswith("data:image/png;base64,iVBOR"))
        plain = dataset("chat_long_text")[1]
        mixed = dataset("chat_long_mixed")[1]
        self.assertFalse(any("files" in m for m in plain))
        self.assertEqual(20, sum("files" in m for m in mixed))
        self.assertIn("```kotlin", mixed[1]["content"][0]["text"])


if __name__ == "__main__":
    unittest.main()
