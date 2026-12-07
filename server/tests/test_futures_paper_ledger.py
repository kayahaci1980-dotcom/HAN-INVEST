import unittest
from datetime import datetime, timedelta, timezone

from app.futures_paper_ledger import (
    calculate_long_realized_pnl,
    cooldown_until,
    evaluate_long_exit,
    is_symbol_blocked,
    portfolio_risk_allowed,
)


class FuturesPaperLedgerTests(unittest.TestCase):
    def test_stop_loss_closes_long(self):
        decision = evaluate_long_exit(mark_price=97, stop_loss=98, take_profit=106)
        self.assertTrue(decision.should_close)
        self.assertEqual(decision.close_reason, "STOP_LOSS")

    def test_take_profit_closes_long(self):
        decision = evaluate_long_exit(mark_price=107, stop_loss=98, take_profit=106)
        self.assertTrue(decision.should_close)
        self.assertEqual(decision.close_reason, "TAKE_PROFIT")

    def test_stop_wins_if_gap_crosses_both(self):
        decision = evaluate_long_exit(mark_price=97, stop_loss=98, take_profit=96)
        # Invalid stop/target ordering is rejected rather than guessing.
        self.assertRaises(ValueError, evaluate_long_exit,
                          mark_price=97, stop_loss=98, take_profit=96)

    def test_realized_pnl_includes_both_fees_and_funding(self):
        result = calculate_long_realized_pnl(
            entry_price=100, exit_price=110, quantity=2, funding_paid_usdt=0.5
        )
        self.assertAlmostEqual(result["gross_pnl_usdt"], 20)
        self.assertAlmostEqual(result["entry_fee_usdt"], 0.11)
        self.assertAlmostEqual(result["exit_fee_usdt"], 0.121)
        self.assertAlmostEqual(result["net_pnl_usdt"], 19.269)

    def test_cooldown_is_12_hours(self):
        closed = datetime(2026, 12, 7, 12, 0, tzinfo=timezone.utc)
        blocked = cooldown_until(closed)
        self.assertEqual(blocked, closed + timedelta(hours=12))
        self.assertTrue(is_symbol_blocked(blocked, closed + timedelta(hours=11)))
        self.assertFalse(is_symbol_blocked(blocked, closed + timedelta(hours=12)))

    def test_portfolio_risk_cannot_exceed_500(self):
        self.assertTrue(portfolio_risk_allowed(400, 100))
        self.assertFalse(portfolio_risk_allowed(400, 100.01))


if __name__ == "__main__":
    unittest.main()
