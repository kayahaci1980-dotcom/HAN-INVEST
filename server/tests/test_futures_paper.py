import unittest

from app.futures_paper import build_risk_plan
from app.main import app as api_app


class FuturesPaperRiskTests(unittest.TestCase):
    def test_risk_endpoint_is_registered(self):
        paths = {route.path for route in api_app.routes}
        self.assertIn("/api/v1/futures/paper/risk-check", paths)

    def test_position_respects_trade_and_portfolio_risk_caps(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            maintenance_margin_rate=0.005,
        )
        self.assertTrue(plan.accepted, plan.reason)
        self.assertLessEqual(plan.estimated_loss_at_stop_usdt, 100.0)
        self.assertLessEqual(plan.portfolio_risk_after_usdt, 500.0)
        self.assertLessEqual(plan.margin_usdt, 500.0)
        self.assertAlmostEqual(plan.take_profit_price, 106.0)

    def test_aggregate_risk_cap_blocks_new_position(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            open_risk_usdt=500.0,
            maintenance_margin_rate=0.005,
        )
        self.assertFalse(plan.accepted)
        self.assertIn("лимит риска", plan.reason)

    def test_margin_reserve_limits_total_allocated_margin(self):
        plan = build_risk_plan(
            entry_price=100.0,
            stop_price=98.0,
            atr=1.0,
            open_margin_usdt=7_999.0,
            maintenance_margin_rate=0.005,
        )
        self.assertTrue(plan.accepted, plan.reason)
        self.assertLessEqual(plan.portfolio_margin_after_usdt, 8_000.0)

    def test_missing_exchange_maintenance_margin_blocks_plan(self):
        plan = build_risk_plan(entry_price=100.0, stop_price=98.0, atr=1.0)
        self.assertFalse(plan.accepted)
        self.assertIn("maintenance margin", plan.reason)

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


if __name__ == "__main__":
    unittest.main()
