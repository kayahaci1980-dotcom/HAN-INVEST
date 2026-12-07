import unittest

from app.futures_market import evaluate_hot_volume
from app.main import app as api_app


def make_candles(*, hot_last_five=True, prior_hot_hours=0, price_change=5.0):
    rows = []
    for i in range(200):
        close = 100.0
        turnover = 10_000.0
        if prior_hot_hours and 150 <= i < 150 + prior_hot_hours:
            turnover = 30_000.0
        if hot_last_five and 194 <= i <= 198:
            turnover = 60_000.0
        if 194 <= i <= 198:
            close = 100.0 + (i - 194) * price_change / 4.0
        rows.append([
            str(i * 3_600_000), str(close), str(close * 1.01),
            str(close * 0.99), str(close), "1000", str(turnover),
        ])
    # Bybit V5 sends newest first; final item in chronological order is still forming.
    return list(reversed(rows))


class FuturesMarketScannerTests(unittest.TestCase):
    def test_scan_endpoint_is_registered(self):
        paths = {route.path for route in api_app.routes}
        self.assertIn("/api/v1/futures/paper/scan", paths)

    def test_hot_volume_pattern_passes(self):
        result = evaluate_hot_volume(make_candles(), 1_000_000)
        self.assertTrue(result["eligible"], result["reason"])
        self.assertGreaterEqual(result["five_hour_average_multiple"], 5.0)
        self.assertGreaterEqual(result["growth_window_turnover_usdt"], 200_000)

    def test_daily_turnover_outside_range_is_rejected(self):
        result = evaluate_hot_volume(make_candles(), 50_000)
        self.assertFalse(result["eligible"])
        self.assertIn("100k", result["reason"])

    def test_old_volume_spikes_make_pattern_stale(self):
        result = evaluate_hot_volume(make_candles(prior_hot_hours=7), 1_000_000)
        self.assertFalse(result["eligible"])
        self.assertFalse(result["checks"]["previous_48h_was_normal"])

    def test_price_move_above_25_percent_is_rejected(self):
        result = evaluate_hot_volume(make_candles(price_change=30.0), 1_000_000)
        self.assertFalse(result["eligible"])
        self.assertFalse(result["checks"]["price_move_between_0_and_25_pct"])


if __name__ == "__main__":
    unittest.main()
