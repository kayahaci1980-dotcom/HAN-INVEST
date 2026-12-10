import unittest

from app.futures_paper import build_risk_plan
from app.main import app as api_app


class FuturesPaperRiskTests(unittest.TestCase):
    def test_risk_endpoint_is_registered(self):
        paths = {route.path for route in api_app.routes}
        self.assertIn("/api/v1/futures/paper/risk-check", paths)
        self.assertIn("/api/v1/futures/paper/risk-check/bybit", paths)
        self.assertIn("/api/v1/futures/paper/risk-tiers/{symbol}", paths)
        self.assertIn("/api/v1/futures/paper/state", paths)

    def test_position_respects_trade_and_portfolio_risk_caps(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            maintenance_margin_rate=0.005,
        )
        self.assertTrue(plan.accepted, plan.reason)
        self.assertLessEqual(plan.estimated_loss_at_stop_usdt, 100.0)
        self.assertLessEqual(plan.portfolio_risk_after_usdt, 1_000.0)
        self.assertLessEqual(plan.margin_usdt, 1_000.0)
        self.assertAlmostEqual(plan.take_profit_price, 106.0)

    def test_aggregate_risk_cap_blocks_new_position(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            open_risk_usdt=1_000.0,
            maintenance_margin_rate=0.005,
        )
        self.assertFalse(plan.accepted)
        self.assertIn("лимит риска", plan.reason)

    def test_margin_reserve_limits_total_allocated_margin(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            open_margin_usdt=8_999.0,
            maintenance_margin_rate=0.005,
        )
        self.assertTrue(plan.accepted, plan.reason)
        self.assertLessEqual(plan.portfolio_margin_after_usdt, 9_500.0)

    def test_missing_exchange_maintenance_margin_blocks_plan(self):
        plan = build_risk_plan(entry_price=100.0, stop_price=98.0, atr=1.0)
        self.assertFalse(plan.accepted)
        self.assertIn("maintenance margin", plan.reason)


    def test_bybit_isolated_long_liquidation_formula_includes_extra_margin(self):
        from app.futures_paper import calculate_isolated_long_liquidation_price

        price = calculate_isolated_long_liquidation_price(
            entry_price=40_000.0,
            quantity=1.0,
            leverage=50,
            maintenance_margin_rate=0.005,
            mm_deduction=0.0,
            extra_margin_usdt=3_000.0,
        )
        self.assertAlmostEqual(price, 36_380.25, places=2)

    def test_live_risk_tier_limits_leverage_and_uses_mm_deduction(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            risk_tiers=[
                {
                    "id": 1,
                    "risk_limit_value": 1_000.0,
                    "maintenance_margin_rate": 0.01,
                    "max_leverage": 5.0,
                    "mm_deduction": 0.0,
                },
                {
                    "id": 2,
                    "risk_limit_value": 5_000.0,
                    "maintenance_margin_rate": 0.02,
                    "max_leverage": 3.0,
                    "mm_deduction": 10.0,
                },
            ],
        )
        self.assertTrue(plan.accepted, plan.reason)
        self.assertEqual(plan.risk_tier_id, 2)
        self.assertEqual(plan.leverage, 3)
        self.assertEqual(plan.maintenance_margin_rate, 0.02)
        self.assertEqual(plan.maintenance_margin_deduction_usdt, 10.0)
        self.assertEqual(plan.liquidation_check, "BYBIT_RISK_TIER_FORMULA")
        self.assertLess(plan.estimated_liquidation_price, 97.5)


    def test_position_above_all_returned_risk_tiers_is_rejected(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            risk_tiers=[
                {
                    "id": 1,
                    "risk_limit_value": 100.0,
                    "maintenance_margin_rate": 0.01,
                    "max_leverage": 5.0,
                    "mm_deduction": 0.0,
                }
            ],
        )
        self.assertFalse(plan.accepted)
        self.assertIn("risk tiers", plan.reason)

    def test_risk_tier_formula_does_not_claim_exchange_validation_without_tiers(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            maintenance_margin_rate=0.005,
        )
        self.assertTrue(plan.accepted, plan.reason)
        self.assertEqual(plan.liquidation_check, "ESTIMATE_ONLY")
        self.assertIsNone(plan.risk_tier_id)

    def test_stop_outside_two_to_ten_percent_is_rejected(self):
        too_tight = build_risk_plan(
            entry_price=100.0, stop_price=99.0, atr=0.5,
            maintenance_margin_rate=0.005,
        )
        too_wide = build_risk_plan(
            entry_price=100.0, stop_price=89.0, atr=1.0,
            maintenance_margin_rate=0.005,
        )
        self.assertFalse(too_tight.accepted)
        self.assertFalse(too_wide.accepted)


    def test_stop_is_below_five_hour_low_by_quarter_atr(self):
        from app.futures_paper import calculate_long_stop_from_hourly_candles

        candles = []
        for index in range(20):
            close = 100.0
            high = 101.0
            low = 99.0
            if index == 18:
                low = 95.0
            candles.append([
                str(index * 3_600_000), str(close), str(high), str(low),
                str(close), "1000", "100000",
            ])
        stop, atr = calculate_long_stop_from_hourly_candles(
            list(reversed(candles)), 100.0
        )
        self.assertGreater(atr, 0)
        self.assertLess(stop, 95.0)
        self.assertAlmostEqual(stop, 95.0 - 0.25 * atr)

    def test_stop_helper_skips_structure_stop_wider_than_ten_percent(self):
        from app.futures_paper import calculate_long_stop_from_hourly_candles

        candles = []
        for index in range(20):
            low = 70.0 if index >= 15 else 99.0
            high = 101.0
            close = 100.0
            candles.append([
                str(index * 3_600_000), str(close), str(high), str(low),
                str(close), "1000", "100000",
            ])
        with self.assertRaisesRegex(ValueError, "дальше 10%"):
            calculate_long_stop_from_hourly_candles(
                list(reversed(candles)), 100.0
            )

    def test_stop_helper_widens_tight_structure_stop_to_two_percent(self):
        from app.futures_paper import calculate_long_stop_from_hourly_candles

        candles = []
        for index in range(20):
            candles.append([
                str(index * 3_600_000), "100.0", "101.0", "99.0",
                "100.0", "1000", "100000",
            ])
        stop, _ = calculate_long_stop_from_hourly_candles(
            list(reversed(candles)), 100.0
        )
        self.assertAlmostEqual(stop, 98.0)


    def test_1000_usdt_is_margin_cap_not_trade_loss(self):
        tight_stop = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            maintenance_margin_rate=0.005,
        )
        self.assertTrue(tight_stop.accepted, tight_stop.reason)
        self.assertLessEqual(tight_stop.margin_usdt, 1_000.0)
        self.assertLessEqual(tight_stop.estimated_loss_at_stop_usdt, 100.0)

    def test_margin_can_be_reduced_below_1000_to_keep_risk_at_100(self):
        wide_stop = build_risk_plan(
            entry_price=100.0,
            stop_price=90.0,
            atr=2.0,
            maintenance_margin_rate=0.005,
        )
        self.assertTrue(wide_stop.accepted, wide_stop.reason)
        self.assertLess(wide_stop.margin_usdt, 1_000.0)
        self.assertLessEqual(wide_stop.estimated_loss_at_stop_usdt, 100.0)


if __name__ == "__main__":
    unittest.main()
