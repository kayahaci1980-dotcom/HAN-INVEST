package com.haninvest.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Spinner
import android.widget.ArrayAdapter
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class CryptoScanner(private val context: Context) {
    private val blue = Color.rgb(76, 67, 245)
    private val orange = Color.rgb(255, 157, 45)
    private val purple = Color.rgb(177, 66, 255)
    private val dark = Color.rgb(242, 244, 255)
    private val muted = Color.rgb(158, 169, 197)
    private val page = Color.rgb(8, 12, 30)

    private data class ExchangeResult(
        val exchange: String,
        val source: String,
        val scanned: Int,
        val eligible: Int,
        val btcState: String,
        val btcAvailable: Boolean,
        val assets: List<JSONObject>,
        val error: String? = null
    )

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun formatNumber(value: Double, digits: Int = 6): String =
        if (value.isNaN() || value.isInfinite()) "—"
        else String.format(Locale.US, "%,.${digits}f", value)

    private fun rounded(color: Int, radius: Int = 14) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    private fun buttonStyle(button: Button, color: Int) {
        button.setTextColor(Color.WHITE)
        button.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(color, purple)).apply { cornerRadius = dp(12).toFloat() }
        button.isAllCaps = false
    }

    fun createView(): View {
        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(label("₿ Криптосканер HAN INVEST", 21f, dark, true))
        section.addView(label(
            "В разделе Рынок LIVE анализируется только Bybit.",
            13f, muted
        ))

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(Color.rgb(13, 21, 46))
            elevation = dp(2).toFloat()
        }
        panel.addView(label("РАСЧЁТ РАЗМЕРА ПОЗИЦИИ", 13f, muted, true))
        val capitalInput = EditText(context).apply {
            hint = "Ваш капитал в USDT"
            setText("100")
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 14f
            setSingleLine(true)
        }
        val riskInput = EditText(context).apply {
            hint = "Риск на сделку, %"
            setText("1")
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 14f
            setSingleLine(true)
        }
        panel.addView(capitalInput)
        panel.addView(riskInput)
        panel.addView(label(
            "По умолчанию риск 1% капитала. Только Spot, без кредитного плеча.",
            12f, muted
        ))

        val tabs = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(14), 0, dp(10))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rounded(Color.rgb(17, 25, 52))
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(content)
        }
        val status = label("Загрузка данных Bybit...", 14f, dark)
        val refresh = Button(context).apply {
            text = "Обновить Bybit"
            buttonStyle(this, blue)
        }
        panel.addView(status)
        panel.addView(refresh)
        panel.visibility = View.GONE
        section.addView(tabs)
        section.addView(scroll)
        section.addView(panel)

        var selectedTab = "HOME"
        lateinit var render: () -> Unit
        val paperPrefs = context.getSharedPreferences("han_invest_paper", Context.MODE_PRIVATE)
        var paperCash = paperPrefs.getFloat("cash_usdt", 1000f).toDouble()
        var paperPositions = try { JSONObject(paperPrefs.getString("positions", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        var paperHistory = try { JSONArray(paperPrefs.getString("history", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        var serverPaperState: JSONObject? = null
        var serverPaperError: String? = null
        var serverPaperLoading = false
        lateinit var refreshPaperServer: () -> Unit
        lateinit var togglePaperServer: (Boolean) -> Unit
        fun savePaper() {
            paperPrefs.edit().putFloat("cash_usdt", paperCash.toFloat())
                .putString("positions", paperPositions.toString())
                .putString("history", paperHistory.toString()).apply()
        }
        fun paperTrade(exchange: String, symbol: String, price: Double, buyAmount: Double?, sellAll: Boolean) {
            if (!price.isFinite() || price <= 0.0) return
            val key = exchange + ":" + symbol
            val old = paperPositions.optJSONObject(key) ?: JSONObject()
            val oldQty = old.optDouble("quantity", 0.0)
            val oldCost = old.optDouble("cost_usdt", 0.0)
            val feeRate = 0.001
            if (buyAmount != null) {
                val amount = buyAmount
                val fee = amount * feeRate
                if (amount < 1.0 || amount + fee > paperCash) {
                    status.text = "Недостаточно виртуальных USDT или сумма меньше 1 USDT."
                    return
                }
                val qty = amount / price
                paperCash -= amount + fee
                paperPositions.put(key, JSONObject().put("exchange", exchange).put("symbol", symbol)
                    .put("quantity", oldQty + qty).put("cost_usdt", oldCost + amount + fee))
                paperHistory.put(JSONObject().put("side", "BUY").put("exchange", exchange).put("symbol", symbol)
                    .put("price", price).put("quantity", qty).put("value_usdt", amount).put("fee_usdt", fee)
                    .put("time", System.currentTimeMillis()))
                status.text = "Виртуальная покупка " + symbol + " на " + formatNumber(amount, 2) + " USDT."
            } else if (sellAll) {
                if (oldQty <= 0.0) {
                    status.text = "Нет открытой позиции " + symbol + "."
                    return
                }
                val gross = oldQty * price
                val fee = gross * feeRate
                val net = gross - fee
                val pnl = net - oldCost
                paperCash += net
                paperPositions.remove(key)
                paperHistory.put(JSONObject().put("side", "SELL").put("exchange", exchange).put("symbol", symbol)
                    .put("price", price).put("quantity", oldQty).put("value_usdt", gross).put("fee_usdt", fee)
                    .put("pnl_usdt", pnl).put("time", System.currentTimeMillis()))
                status.text = "Продажа " + symbol + ". Результат: " + formatNumber(pnl, 2) + " USDT."
            }
            savePaper()
            render()
        }

        var capital = 100.0
        var risk = 1.0
        var bybit: ExchangeResult? = null
        var marketContext: JSONObject? = null
        var liveMarketTickers: List<JSONObject> = emptyList()
        var liveMarketTotalPairs = 0
        var liveMarketRisingPairs = 0
        var liveMarketFallingPairs = 0
        var liveMarketUnchangedPairs = 0
        var liveMarketLoading = false
        var liveMarketError: String? = null
        var liveMarketUpdatedAt: Long? = null
        lateinit var refreshLiveMarket: () -> Unit
        var marketExchangeFilter = "ALL"
        var marketMoveFilter = "ALL"
        var liveMarketSearch = ""
        var liveMarketSort = "Объём"
        var selectedChartSymbol = "BTCUSDT"
        var selectedChartInterval = "1"
        var selectedChartCategory = "spot"
        var chartCandles: List<BybitCandle> = emptyList()
        var chartLoading = false
        var chartError: String? = null
        lateinit var loadBybitChart: (String, String) -> Unit
        var loadingCount = 0

        fun addTab(title: String, key: String, color: Int) {
            val b = Button(context).apply {
                text = when (key) {
                    "HOME" -> "⌂\n$title"
                    "MARKET" -> "▥\n$title"
                    "ANALYSIS" -> "◎\n$title"
                    "PAPER" -> "▣\n$title"
                    else -> "◷\n$title"
                }
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                buttonStyle(this, if (selectedTab == key) color else Color.rgb(28, 38, 69))
                layoutParams = LinearLayout.LayoutParams(0, dp(62), 1f).apply {
                    marginEnd = dp(5)
                }
                setOnClickListener {
                    selectedTab = key
                    render()
                    if (key == "PAPER" || key == "HISTORY") refreshPaperServer()
                    if (key == "MARKET") refreshLiveMarket()
                }
            }
            tabs.addView(b)
        }

        fun tradeReady(coin: JSONObject, result: ExchangeResult, maxRisk: Double): Boolean {
            val price = coin.optDouble("price", Double.NaN)
            val atr = coin.optDouble("atr_14", Double.NaN)
            val quoteVolume = coin.optDouble("quote_volume_24h", 0.0)
            return result.error == null &&
                coin.optBoolean("trade_ready", false) &&
                coin.optInt("score", 0) >= 83 &&
                price.isFinite() && price > 0.0 &&
                atr.isFinite() && atr > 0.0 &&
                quoteVolume >= 1_000_000.0
        }

        fun coinCard(coin: JSONObject, exchange: String, result: ExchangeResult, maxRisk: Double) {
            val symbol = coin.optString("symbol", "—")
            val shortSymbol = symbol.removeSuffix("-USDT").removeSuffix("USDT")
            val coinName = coin.optString("name").takeIf { it.isNotBlank() } ?: shortSymbol
            val price = coin.optDouble("price", Double.NaN)
            val score = coin.optInt("score", 0)
            val longScore = coin.optInt("long_score", 0)
            val shortScore = coin.optInt("short_score", 0)
            val serverSignal = coin.optString("signal", "WATCH")
            val buyAllowed = score >= 83 && tradeReady(coin, result, maxRisk)
            val early = coin.optString("early_signal") == "EARLY BUY"
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = rounded(Color.rgb(20, 29, 59), 12)
            }
            val signalText = if (buyAllowed) "АВТОПОКУПКА: оценка 83+"
                else if (early) "EARLY BUY — наблюдение" else "WATCH — наблюдение"
            card.addView(label("$coinName ($shortSymbol)  •  $exchange", 16f, dark, true))
            card.addView(label(
                "Оценка: $score/100   |   Сигнал: $signalText",
                13f, if (buyAllowed) Color.rgb(20, 145, 90) else muted, true
            ))
            card.addView(label(
                "LONG: $longScore/100   |   SHORT: $shortScore/100",
                12f, muted, true
            ))
            val change24 = coin.optString("change_24h_pct", coin.optString("price_change_percent_24h", coin.optString("change_24h", "—")))
            val rsi = coin.optString("rsi_14", coin.optString("rsi", "—"))
            val atrValue = coin.optString("atr_14", coin.optString("atr", "—"))
            val ema20 = coin.optString("ema20", coin.optString("ema_20", coin.optString("ma20", "—")))
            card.addView(label(
                "Цена: ${if (price.isNaN()) "—" else formatNumber(price, 8)} USDT   •   24 ч.: $change24%",
                13f, dark
            ))
            val metrics = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, dp(8))
            }
            listOf("RSI" to rsi, "ATR" to atrValue, "EMA20" to ema20).forEach { (name, value) ->
                val metric = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    background = rounded(Color.rgb(10, 17, 39), 9)
                    layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f).apply { marginEnd = dp(5) }
                }
                metric.addView(label(name, 10f, muted, true))
                metric.addView(label(value, 12f, dark, true))
                metrics.addView(metric)
            }
            card.addView(metrics)
            val detailsButton = Button(context).apply {
                text = "ⓘ  Подробнее об активе"
                textSize = 11f
                buttonStyle(this, blue)
                setOnClickListener {
                    val dialogContent = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(18), dp(10), dp(18), dp(16))
                        background = rounded(Color.rgb(10, 17, 39), 18)
                    }
                    val dialogHeader = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                    }
                    dialogHeader.addView(label("$coinName ($shortSymbol)", 19f, Color.WHITE, true),
                        LinearLayout.LayoutParams(0, -2, 1f))
                    val close = TextView(context).apply {
                        text = "✕"
                        textSize = 23f
                        setTextColor(Color.WHITE)
                        gravity = android.view.Gravity.CENTER
                        setPadding(dp(12), dp(5), dp(5), dp(5))
                    }
                    dialogHeader.addView(close)
                    dialogContent.addView(dialogHeader)
                    dialogContent.addView(label("Биржа: $exchange", 13f, muted))
                    dialogContent.addView(label("Оценка: $score / 100", 16f, purple, true))
                    dialogContent.addView(label("Сигнал: $signalText", 13f, dark, true))
                    dialogContent.addView(label("Цена: ${if (price.isNaN()) "—" else formatNumber(price, 8)} USDT", 14f, dark))
                    dialogContent.addView(label("Изменение за 24 часа: $change24%", 14f, dark))
                    dialogContent.addView(label("RSI (14): $rsi", 14f, dark))
                    dialogContent.addView(label("ATR (14): $atrValue", 14f, dark))
                    dialogContent.addView(label("EMA20: $ema20", 14f, dark))
                    dialogContent.addView(label("MA20: ${coin.optString("ma20", "—")}", 14f, dark))
                    dialogContent.addView(label("MA50: ${coin.optString("ma50", "—")}", 14f, dark))
                    dialogContent.addView(label("ATR дневной: ${coin.optString("atr_14_1d", "—")}", 14f, dark))
                    dialogContent.addView(label("Сила против BTC: ${coin.optString("relative_strength_vs_btc_24h_pct", "—")}%", 14f, dark))
                    dialogContent.addView(label("Объём к среднему: ${coin.optString("volume_ratio", "—")}x", 14f, dark))
                    if (buyAllowed) {
                        val sizing = coin.optJSONObject("position_sizing")
                        dialogContent.addView(label("Вход: ${coin.optString("entry_price", "—")}", 14f, dark))
                        dialogContent.addView(label("Stop Loss: ${coin.optString("stop_loss", "—")}", 14f, dark))
                        dialogContent.addView(label("Take Profit: ${coin.optString("take_profit", "—")}", 14f, dark))
                        dialogContent.addView(label("Количество: ${sizing?.optString("quantity", "—")}", 14f, dark))
                        dialogContent.addView(label("Размер позиции: ${sizing?.optString("position_value_usdt", "—")} USDT", 14f, dark))
                        dialogContent.addView(label("Риск при Stop Loss: ${sizing?.optString("potential_loss_at_stop_usdt", "—")} USDT", 14f, dark))
                    }
                    val detailDialog = android.app.AlertDialog.Builder(context)
                        .setView(dialogContent)
                        .create()
                    close.setOnClickListener { detailDialog.dismiss() }
                    detailDialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
                    detailDialog.show()
                    detailDialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
                    detailDialog.window?.setLayout(
                        (resources.displayMetrics.widthPixels * 0.92).toInt(),
                        android.view.WindowManager.LayoutParams.WRAP_CONTENT
                    )
                }
            }
            card.addView(detailsButton)
            if (selectedTab == "ANALYSIS") {
                val manualBuyButton = Button(context).apply {
                    text = "Купить вручную • Bybit Futures PAPER"
                    textSize = 12f
                    buttonStyle(this, Color.rgb(20, 145, 90))
                    setOnClickListener {
                        isEnabled = false
                        text = "Покупка..."
                        Thread {
                            var response: JSONObject? = null
                            var error: String? = null
                            try {
                                val connection = URL("https://han-invest-api-test.onrender.com/api/v1/futures/paper/manual-open").openConnection() as HttpURLConnection
                                try {
                                    connection.requestMethod = "POST"
                                    connection.connectTimeout = 15000
                                    connection.readTimeout = 30000
                                    connection.doOutput = true
                                    connection.setRequestProperty("Content-Type", "application/json")
                                    connection.setRequestProperty("Accept", "application/json")
                                    val body = JSONObject().put("symbol", symbol.uppercase(Locale.US).removeSuffix("-USDT").let { if (it.endsWith("USDT")) it else it + "USDT" }).toString()
                                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                                    val code = connection.responseCode
                                    val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                                    val raw = stream?.bufferedReader()?.use { it.readText() } ?: ""
                                    if (code !in 200..299) throw Exception("HTTP $code: $raw")
                                    response = JSONObject(raw)
                                } finally {
                                    connection.disconnect()
                                }
                            } catch (e: Exception) {
                                error = e.message ?: "Ошибка ручной покупки"
                            }
                            Handler(Looper.getMainLooper()).post {
                                if (response != null) {
                                    serverPaperError = null
                                    status.text = "Ручная виртуальная покупка $symbol через Bybit Futures PAPER выполнена."
                                    refreshPaperServer()
                                } else {
                                    status.text = "Покупка не выполнена: " + (error ?: "неизвестная ошибка")
                                }
                                render()
                            }
                        }.start()
                    }
                }
                card.addView(manualBuyButton)
            }
            card.addView(label(
                "MA20: ${coin.optString("ma20", "—")}   |   MA50: ${coin.optString("ma50", "—")}   |   ATR(14): ${coin.optString("atr_14_1d", coin.optString("atr_14", "—"))}",
                11f, muted
            ))
            card.addView(label(
                "Сила против BTC: ${coin.optString("relative_strength_vs_btc_24h_pct", "—")}%   •   Объём к среднему: ${coin.optString("volume_ratio", "—")}x",
                11f, muted
            ))
            if (buyAllowed) {
                card.addView(label(
                    "Вход: ${coin.optString("entry_price", "—")}   |   Stop Loss: ${coin.optString("stop_loss", "—")}   |   Take Profit: ${coin.optString("take_profit", "—")}",
                    13f, dark
                ))
                val sizing = coin.optJSONObject("position_sizing")
                if (sizing != null) {
                    card.addView(label(
                        "Количество: ${sizing.optString("quantity", "—")}   |   Позиция: ${sizing.optString("position_value_usdt", "—")} USDT",
                        13f, dark
                    ))
                    card.addView(label(
                        "Риск при Stop Loss: ${sizing.optString("potential_loss_at_stop_usdt", "—")} USDT (лимит ${formatNumber(maxRisk, 2)} USDT)",
                        13f, dark, true
                    ))
                } else {
                    card.addView(label(
                        "Расчёт размера позиции пока недоступен; автоматическая покупка заблокирована.",
                        12f, Color.rgb(190, 90, 45), true
                    ))
                }
            } else if (serverSignal == "BUY") {
                card.addView(label(
                    "BUY заблокирован: не все проверки подтверждены или расчёт риска превышает лимит.",
                    12f, Color.rgb(190, 70, 55), true
                ))
            }
            content.addView(card)
            content.addView(View(context).apply {
                layoutParams = LinearLayout.LayoutParams(1, dp(9))
            })
        }

        loadBybitChart = { symbolInput, intervalInput ->
            val normalizedInput = symbolInput.trim().uppercase().replace("/", "").replace("-", "").replace(" ", "")
            val symbol = if (normalizedInput.isNotBlank() && !normalizedInput.endsWith("USDT")) normalizedInput + "USDT" else normalizedInput
            val interval = intervalInput
            if (symbol.isBlank() || !symbol.endsWith("USDT")) {
                chartError = "Введите тикер, например BTC или BTCUSDT"
                chartCandles = emptyList()
                render()
            } else if (!chartLoading) {
                selectedChartSymbol = symbol
                selectedChartInterval = interval
                val requestedCategory = selectedChartCategory
                chartLoading = true
                chartError = null
                render()
                Thread {
                    var candles = emptyList<BybitCandle>()
                    var error: String? = null
                    try {
                        val sourceInterval = if (interval == "10") "1" else interval
                        val limit = if (interval == "10") 1000 else 200
                        val url = "https://api.bybit.com/v5/market/kline?category=$requestedCategory&symbol=$symbol&interval=$sourceInterval&limit=$limit"
                        val connection = URL(url).openConnection() as HttpURLConnection
                        val json = try {
                            connection.requestMethod = "GET"
                            connection.connectTimeout = 25000
                            connection.readTimeout = 35000
                            connection.setRequestProperty("Accept", "application/json")
                            if (connection.responseCode !in 200..299) throw Exception("HTTP ${connection.responseCode}")
                            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        } finally {
                            connection.disconnect()
                        }
                        if (json.optInt("retCode", -1) != 0) throw Exception(json.optString("retMsg", "Bybit API error"))
                        val raw = json.optJSONObject("result")?.optJSONArray("list") ?: JSONArray()
                        val parsed = (0 until raw.length()).mapNotNull { index ->
                            val row = raw.optJSONArray(index) ?: return@mapNotNull null
                            if (row.length() < 6) return@mapNotNull null
                            BybitCandle(
                                time = row.optString(0).toLongOrNull() ?: return@mapNotNull null,
                                open = row.optString(1).toDoubleOrNull() ?: return@mapNotNull null,
                                high = row.optString(2).toDoubleOrNull() ?: return@mapNotNull null,
                                low = row.optString(3).toDoubleOrNull() ?: return@mapNotNull null,
                                close = row.optString(4).toDoubleOrNull() ?: return@mapNotNull null,
                                volume = row.optString(5).toDoubleOrNull() ?: 0.0
                            )
                        }.sortedBy { it.time }
                        candles = if (interval == "10") {
                            parsed.groupBy { (it.time / 600000L) * 600000L }
                                .toSortedMap()
                                .map { (bucket, group) ->
                                    BybitCandle(
                                        time = bucket,
                                        open = group.first().open,
                                        high = group.maxOf { it.high },
                                        low = group.minOf { it.low },
                                        close = group.last().close,
                                        volume = group.sumOf { it.volume }
                                    )
                                }.takeLast(200)
                        } else parsed
                        if (candles.isEmpty()) throw Exception("Bybit не вернул свечи для $symbol")
                    } catch (e: Exception) {
                        error = e.message ?: "Не удалось загрузить свечи"
                    }
                    Handler(Looper.getMainLooper()).post {
                        if (error == null) chartCandles = candles
                        chartError = error
                        chartLoading = false
                        render()
                    }
                }.start()
            }
        }

        render = {
            tabs.removeAllViews()
            addTab("Главная", "HOME", purple)
            addTab("Live Market Bybit", "MARKET", blue)
            addTab("Анализ", "ANALYSIS", blue)
            addTab("PAPER", "PAPER", Color.rgb(20, 145, 90))
            addTab("История", "HISTORY", purple)
            content.removeAllViews()
            content.addView(label(
                when (selectedTab) {
                    "MARKET" -> "LIVE MARKET BYBIT"
                    "ANALYSIS" -> "АНАЛИЗ — ТЕХНИЧЕСКИЕ ПОКАЗАТЕЛИ"
                    "PAPER" -> "PAPER TRADING — ВИРТУАЛЬНЫЙ СЧЁТ"
                    "HISTORY" -> "ИСТОРИЯ СДЕЛОК"
                    else -> "HAN INVEST — ГЛАВНАЯ"
                }, 17f, dark, true
            ))
            if (selectedTab == "HISTORY") {
                val remoteHistory = serverPaperState?.optJSONArray("history") ?: JSONArray()
                if (remoteHistory.length() == 0) content.addView(label("История серверных сделок пока пуста или ещё загружается.", 13f, muted))
                for (i in remoteHistory.length() - 1 downTo maxOf(0, remoteHistory.length() - 100)) {
                    val trade = remoteHistory.optJSONObject(i) ?: continue
                    val tradeSide = trade.optString("side")
                    val sideLabel = when (tradeSide) {
                        "SHORT_OPEN" -> "ОТКРЫТИЕ SHORT"
                        "SHORT_COVER" -> "ЗАКРЫТИЕ SHORT"
                        "BUY" -> "ОТКРЫТИЕ LONG"
                        "SELL" -> "ЗАКРЫТИЕ LONG"
                        else -> tradeSide
                    }
                    content.addView(label(sideLabel + " • " + trade.optString("symbol") + " • " + trade.optString("exchange"), 14f, dark, true))
                    val pnlText = if (trade.isNull("pnl_usdt")) "Открыта позиция" else
                        "Результат: " + (if (trade.optDouble("pnl_usdt") >= 0) "+" else "") +
                            formatNumber(trade.optDouble("pnl_usdt"), 3) + " USDT"
                    content.addView(label("Цена: " + formatNumber(trade.optDouble("price"), 8) + " • " + pnlText, 12f, muted))
                    val closedAt = trade.optString("closed_at", "")
                    if (closedAt.isNotBlank() && closedAt != "null") {
                        val closeReason = trade.optString(
                            "close_reason_label",
                            trade.optString("reason", "Причина не указана")
                        )
                        val closeTime = closedAt.replace("T", " ").removeSuffix("Z")
                        content.addView(label("Причина закрытия: $closeReason", 12f, dark, true))
                        content.addView(label("Время закрытия (UTC): $closeTime", 11f, muted))
                    }
                }
                val reloadHistory = Button(context).apply { text = "Обновить историю"; buttonStyle(this, blue); setOnClickListener { refreshPaperServer() } }
                content.addView(reloadHistory)
            } else if (selectedTab == "PAPER") {
                content.addView(label("ПРАВИЛА АВТОМАТИЧЕСКОЙ ТОРГОВЛИ", 13f, dark, true))
                content.addView(label(
                    "Покупка: оценка 83+ без ожидания BUY.\\n" +
                    "Продажа: убыток −2% или оценка ниже 83.\\n" +
                    "При +10%: продать и сразу купить ту же криптовалюту заново, даже если оценка ниже 83.",
                    12f, muted
                ))
                content.addView(label("СЕРВЕРНЫЙ АВТОМАТИЧЕСКИЙ СЧЁТ", 14f, Color.rgb(20, 145, 90), true))
                val remote = serverPaperState
                if (remote == null) {
                    content.addView(label(
                        serverPaperError ?: "Нажмите «Обновить серверный счёт», чтобы проверить круглосуточный режим.",
                        12f, if (serverPaperError == null) muted else Color.RED
                    ))
                } else {
                    val serverEnabled = remote.optBoolean("enabled", false)
                    val persistent = remote.optBoolean("storage_persistent_configured", false)
                    content.addView(label(
                        if (serverEnabled) "Автоматический режим: ВКЛЮЧЁН" else "Автоматический режим: ВЫКЛЮЧЕН",
                        14f, if (serverEnabled) Color.rgb(20, 145, 90) else muted, true
                    ))
                    content.addView(label(
                        "ОСТАТОК СРЕДСТВ: " + formatNumber(remote.optDouble("cash_usdt"), 2) + " USDT",
                        15f, dark, true
                    ))
                    content.addView(label(
                        "В ОТКРЫТЫХ ПОЗИЦИЯХ: " + formatNumber(remote.optDouble("holdings_value_usdt"), 2) +
                            " USDT • ОБЩИЙ БАЛАНС: " + formatNumber(remote.optDouble("equity_usdt"), 2) + " USDT",
                        13f, dark
                    ))
                    content.addView(label(
                        "ПРИБЫЛЬ: +" + formatNumber(remote.optDouble("profit_usdt"), 2) +
                            " USDT • УБЫТОК: -" + formatNumber(remote.optDouble("loss_usdt"), 2) + " USDT",
                        13f, Color.rgb(20, 145, 90), true
                    ))
                    content.addView(label(
                        "ИТОГОВЫЙ РЕЗУЛЬТАТ: " +
                            (if (remote.optDouble("net_pnl_usdt") >= 0) "+" else "") +
                            formatNumber(remote.optDouble("net_pnl_usdt"), 2) + " USDT",
                        13f, if (remote.optDouble("net_pnl_usdt") >= 0) Color.rgb(20, 145, 90) else Color.RED, true
                    ))
                    content.addView(label(
                        if (persistent) "Хранилище: постоянный диск подключён"
                        else "Хранилище временное — запуск заблокирован до настройки постоянного диска.",
                        12f, if (persistent) Color.rgb(20, 145, 90) else Color.rgb(190, 90, 45)
                    ))
                    val remotePositions = remote.optJSONArray("open_positions") ?: JSONArray()
                    for (i in 0 until remotePositions.length()) {
                        val p = remotePositions.optJSONObject(i) ?: continue
                        val symbol = p.optString("symbol")
                        val exchange = p.optString("exchange")
                        val side = p.optString("direction", p.optString("side", "LONG")).uppercase()
                        content.addView(label(
                            symbol + " • " + side + " • " + exchange +
                                " • Вход " + formatNumber(p.optDouble("entry_price"), 8) +
                                " • Сейчас " + formatNumber(p.optDouble("last_price"), 8),
                            12f, dark, true
                        ))
                        val quantity = p.optDouble("quantity")
                        val entryPrice = p.optDouble("entry_price")
                        val lastPrice = p.optDouble("last_price")
                        // Use the same server-calculated unrealized P/L as the account totals.
                        val estimatedPnl = p.optDouble("unrealized_pnl_usdt", 0.0)
                        content.addView(label(
                            "Количество: " + formatNumber(quantity, 8) +
                                " • Вход: " + formatNumber(entryPrice * quantity, 2) + " USDT",
                            11f, muted
                        ))
                        content.addView(label(
                            "Результат сейчас: " + (if (estimatedPnl >= 0) "+" else "") +
                                formatNumber(estimatedPnl, 3) + " USDT (оценка до закрытия)",
                            12f, if (estimatedPnl >= 0) Color.rgb(20, 190, 115) else Color.rgb(235, 85, 85), true
                        ))
                        val manualSell = Button(context).apply {
                            text = if (side == "SHORT") "Закрыть виртуальный SHORT" else "Продать виртуальную LONG"
                            buttonStyle(this, orange)
                            isEnabled = !serverPaperLoading
                            setOnClickListener {
                                isEnabled = false
                                Thread {
                                    var error: String? = null
                                    var updated: JSONObject? = null
                                    try {
                                        val connection = URL("https://han-invest-api-test.onrender.com/api/v1/paper/sell")
                                            .openConnection() as HttpURLConnection
                                        try {
                                            connection.requestMethod = "POST"
                                            connection.doOutput = true
                                            connection.connectTimeout = 15000
                                            connection.readTimeout = 20000
                                            connection.setRequestProperty("Content-Type", "application/json")
                                            connection.setRequestProperty("Accept", "application/json")
                                            val body = JSONObject().put("exchange", exchange).put("symbol", symbol).put("side", side).toString()
                                            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                                            val code = connection.responseCode
                                            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                                            val raw = stream?.bufferedReader()?.use { it.readText() } ?: ""
                                            if (code !in 200..299) throw Exception("HTTP $code: $raw")
                                            updated = JSONObject(raw)
                                        } finally { connection.disconnect() }
                                    } catch (e: Exception) { error = e.message ?: "Ошибка продажи" }
                                    Handler(Looper.getMainLooper()).post {
                                        if (updated != null) {
                                            serverPaperState = updated
                                            serverPaperError = null
                                        } else {
                                            serverPaperError = error
                                        }
                                        refreshPaperServer()
                                    }
                                }.start()
                            }
                        }
                        content.addView(manualSell)
                    }
                    val lastScan = remote.optString("last_scan_at", "")
                    if (lastScan.isNotBlank() && lastScan != "null") {
                        content.addView(label("Последняя проверка: $lastScan", 10f, muted))
                    }
                    val remoteError = remote.optString("last_error", "")
                    if (remoteError.isNotBlank() && remoteError != "null") {
                        content.addView(label("Ошибка сканирования: $remoteError", 11f, Color.RED))
                    }
                }
                if (serverPaperError != null) {
                    content.addView(label("Связь с сервером: $serverPaperError", 11f, Color.RED))
                }
                val serverButtons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                val serverRefresh = Button(context).apply {
                    text = if (serverPaperLoading) "Загрузка..." else "Обновить сервер"
                    buttonStyle(this, blue)
                    isEnabled = !serverPaperLoading
                    setOnClickListener { refreshPaperServer() }
                    layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(5) }
                }
                serverButtons.addView(serverRefresh)
                val remoteEnabled = remote?.optBoolean("enabled", false) ?: false
                val storageReady = remote?.optBoolean("storage_persistent_configured", false) ?: false
                val serverToggle = Button(context).apply {
                    text = if (remoteEnabled) "ЭКСТРЕННЫЙ СТОП" else "Запустить авто"
                    buttonStyle(this, if (remoteEnabled) Color.rgb(200, 35, 45) else Color.rgb(20, 145, 90))
                    isEnabled = !serverPaperLoading && remote != null && (remoteEnabled || storageReady)
                    setOnClickListener { togglePaperServer(!remoteEnabled) }
                    layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
                }
                serverButtons.addView(serverToggle)
                content.addView(serverButtons)
                content.addView(label(
                    "Сервер торгует только виртуально: Spot, без плеча. Реальные ордера не отправляются.",
                    11f, muted
                ))
                content.addView(label("ЛОКАЛЬНЫЙ ТЕСТОВЫЙ СЧЁТ (ручной)", 13f, dark, true))
                val livePrices = mutableMapOf<String, Double>()
                bybit?.assets?.forEach { coin ->
                    livePrices["Bybit:" + coin.optString("symbol")] = coin.optDouble("price", 0.0)
                }
                val keys = paperPositions.keys().asSequence().toList()
                var holdingsValue = 0.0
                keys.forEach { key ->
                    val p = paperPositions.optJSONObject(key) ?: return@forEach
                    holdingsValue += p.optDouble("quantity", 0.0) * (livePrices[key] ?: 0.0)
                }
                content.addView(label("Доступно: " + formatNumber(paperCash, 2) + " USDT", 18f, dark, true))
                content.addView(label("Открытые позиции: " + formatNumber(holdingsValue, 2) + " USDT", 14f, dark))
                content.addView(label("Всего на счёте: " + formatNumber(paperCash + holdingsValue, 2) + " USDT", 17f, dark, true))
                content.addView(label("Стартовый депозит $1 000 • комиссия 0,1% на каждую сторону", 12f, muted))
                content.addView(label("ОТКРЫТЫЕ ПОЗИЦИИ", 14f, dark, true))
                if (keys.isEmpty()) content.addView(label("Пока нет покупок. Автоматический серверный счёт работает отдельно от ручного тестового счёта.", 13f, muted))
                keys.forEach { key ->                    val p = paperPositions.optJSONObject(key) ?: return@forEach
                    val price = livePrices[key] ?: 0.0
                    val qty = p.optDouble("quantity", 0.0)
                    val value = qty * price
                    val pnl = value - p.optDouble("cost_usdt", 0.0)
                    content.addView(label(p.optString("symbol") + " • " + p.optString("exchange"), 15f, dark, true))
                    content.addView(label("Количество: " + formatNumber(qty, 8) + " • Стоимость: " + formatNumber(value, 2) + " USDT", 12f, muted))
                    content.addView(label("Прибыль/убыток: " + formatNumber(pnl, 2) + " USDT", 12f, if (pnl >= 0) Color.rgb(20,145,90) else Color.RED))
                    val sell = Button(context).apply { text = "Продать всю позицию"; buttonStyle(this, orange) }
                    sell.setOnClickListener { paperTrade(p.optString("exchange"), p.optString("symbol"), price, null, true) }
                    content.addView(sell)
                }
                content.addView(label("ИСТОРИЯ СДЕЛОК", 14f, dark, true))
                for (i in (paperHistory.length() - 1 downTo maxOf(0, paperHistory.length() - 20))) {
                    val h = paperHistory.optJSONObject(i) ?: continue
                    content.addView(label(h.optString("side") + " " + h.optString("symbol") + " • " + formatNumber(h.optDouble("price"), 8) + " USDT", 12f, dark))
                    if (h.has("pnl_usdt")) content.addView(label("Результат: " + formatNumber(h.optDouble("pnl_usdt"), 2) + " USDT", 12f, muted))
                }
                val reset = Button(context).apply { text = "Сбросить виртуальный счёт до $1 000"; buttonStyle(this, muted) }
                reset.setOnClickListener {
                    paperCash = 1000.0
                    paperPositions = JSONObject()
                    paperHistory = JSONArray()
                    savePaper()
                    render()
                }
                content.addView(reset)
            } else if (selectedTab == "MARKET") {
                content.addView(label("BYBIT SPOT • LIVE MARKET DATA", 13f, dark, true))
                content.addView(label("Реальные рыночные котировки Bybit. Обновление каждые 60 секунд.", 11f, muted))
                if (liveMarketLoading && liveMarketTickers.isEmpty()) {
                    content.addView(label("Загружаем Live Market Bybit…", 13f, muted))
                }
                if (liveMarketTotalPairs > 0) {
                    content.addView(label("Всего пар: $liveMarketTotalPairs USDT", 15f, dark, true))
                    content.addView(label("Растут: $liveMarketRisingPairs", 13f, Color.rgb(20, 190, 115), true))
                    content.addView(label("Снижаются: $liveMarketFallingPairs", 13f, Color.rgb(235, 85, 85), true))
                }
                liveMarketError?.let { content.addView(label("Ошибка загрузки: $it", 12f, Color.RED)) }
                liveMarketUpdatedAt?.let {
                    content.addView(label("Последнее обновление: " + java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(java.util.Date(it)), 10f, muted))
                }
                if (liveMarketTickers.isEmpty() && !liveMarketLoading && liveMarketError == null) {
                    content.addView(label("Ожидаем котировки Bybit…", 13f, muted))
                }
                val chartControls = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = rounded(Color.rgb(10, 17, 39), 12)
                }
                chartControls.addView(label("ГРАФИК BYBIT ${if (selectedChartCategory == "linear") "USDT FUTURES" else "SPOT"}", 14f, dark, true))
                val symbolRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                val symbolInput = EditText(context).apply {
                    setSingleLine(true)
                    hint = "Торговая пара, например BTCUSDT"
                    setText(selectedChartSymbol)
                    textSize = 13f
                    setTextColor(dark)
                    setHintTextColor(muted)
                    inputType = InputType.TYPE_CLASS_TEXT
                    background = rounded(Color.rgb(24, 34, 68), 9)
                    setPadding(dp(9), dp(7), dp(9), dp(7))
                    layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) }
                }
                val loadChartButton = Button(context).apply {
                    text = "Показать"
                    textSize = 11f
                    buttonStyle(this, blue)
                    setOnClickListener { loadBybitChart(symbolInput.text.toString(), selectedChartInterval) }
                }
                symbolRow.addView(symbolInput)
                symbolRow.addView(loadChartButton)
                chartControls.addView(symbolRow)
                val marketTypeRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(7), 0, dp(2))
                }
                listOf("SPOT" to "spot", "USDT FUTURES" to "linear").forEach { (caption, category) ->
                    val marketButton = Button(context).apply {
                        text = caption
                        textSize = 10f
                        buttonStyle(this, if (selectedChartCategory == category) purple else Color.rgb(28, 38, 69))
                        layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(5) }
                        setOnClickListener {
                            if (selectedChartCategory != category) {
                                selectedChartCategory = category
                                chartCandles = emptyList()
                                chartError = null
                                loadBybitChart(selectedChartSymbol, selectedChartInterval)
                            }
                        }
                    }
                    marketTypeRow.addView(marketButton)
                }
                chartControls.addView(marketTypeRow)
                val timeframeRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(7), 0, dp(7))
                }
                listOf("1м" to "1", "10м" to "10", "1ч" to "60", "1д" to "D", "1н" to "W").forEach { (caption, value) ->
                    val timeframeButton = Button(context).apply {
                        text = caption
                        textSize = 10f
                        setPadding(dp(2), 0, dp(2), 0)
                        buttonStyle(this, if (selectedChartInterval == value) purple else Color.rgb(28, 38, 69))
                        layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(4) }
                        setOnClickListener { loadBybitChart(selectedChartSymbol, value) }
                    }
                    timeframeRow.addView(timeframeButton)
                }
                chartControls.addView(timeframeRow)
                if (chartLoading) chartControls.addView(label("Загружаем свечи Bybit…", 11f, muted))
                chartError?.let { chartControls.addView(label("График: $it", 11f, Color.rgb(245, 105, 105))) }
                if (chartCandles.isNotEmpty()) {
                    val last = chartCandles.last()
                    chartControls.addView(label(
                        "$selectedChartSymbol • Цена: ${formatNumber(last.close, 8)} USDT",
                        12f, dark, true
                    ))
                    chartControls.addView(BybitCandlestickView(context).apply {
                        setCandles(chartCandles)
                        layoutParams = LinearLayout.LayoutParams(-1, dp(260))
                    })
                    chartControls.addView(label("Свечи Bybit • Объём торгов внизу графика", 10f, muted))
                } else if (!chartLoading && chartError == null) {
                    chartControls.addView(label("Выберите пару и период, чтобы загрузить свечной график.", 11f, muted))
                }
                content.addView(chartControls)
                content.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(1, dp(10)) })

                val pairTools = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val pairSearch = EditText(context).apply {
                    hint = "Поиск пары"
                    setSingleLine(true)
                    setText(liveMarketSearch)
                    textSize = 12f
                    setTextColor(dark)
                    setHintTextColor(muted)
                    background = rounded(Color.rgb(24, 34, 68), 9)
                    setPadding(dp(9), dp(7), dp(9), dp(7))
                    layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
                }
                val searchButton = Button(context).apply {
                    text = "Найти"
                    textSize = 10f
                    buttonStyle(this, blue)
                    setOnClickListener {
                        liveMarketSearch = pairSearch.text.toString().trim().uppercase()
                        render()
                    }
                }
                val sortButton = Button(context).apply {
                    text = "Сорт.: $liveMarketSort"
                    textSize = 10f
                    buttonStyle(this, purple)
                    setOnClickListener {
                        liveMarketSort = when (liveMarketSort) {
                            "Объём" -> "Изменение"
                            "Изменение" -> "Цена"
                            "Цена" -> "Название"
                            else -> "Объём"
                        }
                        render()
                    }
                }
                pairTools.addView(pairSearch)
                pairTools.addView(searchButton)
                pairTools.addView(sortButton)
                content.addView(pairTools)
                val normalizedSearch = liveMarketSearch.trim().uppercase().replace("/", "").replace("-", "").replace(" ", "")
                val visibleTickers = liveMarketTickers
                    .filter { it.optString("symbol").contains(normalizedSearch, ignoreCase = true) }
                    .let { rows ->
                        when (liveMarketSort) {
                            "Изменение" -> rows.sortedByDescending { it.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0 }
                            "Цена" -> rows.sortedByDescending { it.optString("lastPrice", "0").toDoubleOrNull() ?: 0.0 }
                            "Название" -> rows.sortedBy { it.optString("symbol") }
                            else -> rows.sortedByDescending { it.optString("turnover24h", "0").toDoubleOrNull() ?: 0.0 }
                        }
                    }
                content.addView(label("Найдено пар: ${visibleTickers.size}", 10f, muted))
                if (visibleTickers.isEmpty()) {
                    content.addView(label("Пара не найдена на Bybit Spot. Попробуйте BTC, ETH или SOL.", 11f, Color.rgb(235, 155, 105)))
                }
                visibleTickers.forEach { ticker ->
                    val symbol = ticker.optString("symbol", "—")
                    val price = ticker.optString("lastPrice", "0").toDoubleOrNull() ?: 0.0
                    val changePct = (ticker.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0) * 100.0
                    val turnover = ticker.optString("turnover24h", "0").toDoubleOrNull() ?: 0.0
                    val high = ticker.optString("highPrice24h", "0").toDoubleOrNull() ?: 0.0
                    val low = ticker.optString("lowPrice24h", "0").toDoubleOrNull() ?: 0.0
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(11), dp(12), dp(11))
                        background = rounded(Color.rgb(20, 29, 59), 12)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            selectedChartSymbol = symbol
                            loadBybitChart(symbol, selectedChartInterval)
                        }
                    }
                    card.addView(label("$symbol • BYBIT SPOT", 15f, dark, true))
                    card.addView(label("Цена: " + formatNumber(price, 8) + " USDT", 13f, dark, true))
                    card.addView(label("Изменение 24 ч.: " + (if (changePct >= 0) "+" else "") + formatNumber(changePct, 2) + "%", 12f, if (changePct >= 0) Color.rgb(20, 190, 115) else Color.rgb(235, 85, 85), true))
                    card.addView(label("Оборот 24 ч.: " + formatNumber(turnover, 0) + " USDT", 11f, muted))
                    card.addView(label("Макс.: " + formatNumber(high, 8) + "  •  Мин.: " + formatNumber(low, 8), 11f, muted))
                    content.addView(card)
                    content.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(1, dp(7)) })
                }
            } else {
            val y = bybit
            if (y == null) {
                content.addView(label("Ожидаем данные Bybit.\n${status.text}", 14f, muted))
            } else {
            val maxRisk = capital * risk / 100.0
            if (selectedTab == "HOME" || selectedTab == "MARKET" || selectedTab == "ANALYSIS") {
                marketContext?.let { context ->
                    val market = context.optJSONObject("market")
                    if (market != null && market.optBoolean("available")) {
                        content.addView(label(
                            "ОБЩИЙ КРИПТОРЫНОК  •  ${market.optString("market_state_label", "—")}",
                            14f, dark, true
                        ))
                        content.addView(label(
                            "Доминирование BTC: ${market.optString("btc_dominance_pct", "—")}%  |  Изменение капитализации за 24 ч.: ${market.optString("market_cap_change_24h_pct", "—")}%",
                            12f, muted
                        ))
                        content.addView(label(
                            "Капитализация: ${formatNumber(market.optDouble("total_market_cap_usd", 0.0), 0)} USD",
                            12f, muted
                        ))
                    } else {
                        content.addView(label("Общий рынок: данные временно недоступны.", 12f, muted))
                    }
                    val news = context.optJSONObject("news")
                    if (news != null && news.optBoolean("available")) {
                        content.addView(label("ПОСЛЕДНИЕ КРИПТОНОВОСТИ", 14f, dark, true))
                        val articles = news.optJSONArray("articles") ?: JSONArray()
                        for (i in 0 until minOf(articles.length(), 5)) {
                            val article = articles.optJSONObject(i) ?: continue
                            content.addView(label(
                                "• ${article.optString("title", "")}",
                                12f, dark
                            ))
                            content.addView(label(
                                "${article.optString("source", "Источник")}  |  ${article.optString("sentiment", "Без оценки")}",
                                10f, muted
                            ))
                        }
                    } else {
                        content.addView(label("Новости: источник временно недоступен.", 12f, muted))
                    }
                }
                content.addView(label(
                    "Анализируются только торговые пары Bybit.",
                    12f, muted
                ))
                val combined = mutableListOf<Pair<JSONObject, ExchangeResult>>()
                if (y.error == null) y.assets.forEach { combined.add(it to y) }
                fun baseAssetKey(coin: JSONObject): String {
                    val raw = coin.optString("symbol", "").uppercase().replace("-", "").replace("/", "")
                    return when {
                        raw.endsWith("USDT") -> raw.removeSuffix("USDT")
                        raw.endsWith("USDC") -> raw.removeSuffix("USDC")
                        else -> raw
                    }
                }
                val rankedAll = combined.sortedWith(
                    compareByDescending<Pair<JSONObject, ExchangeResult>> { it.first.optInt("score", 0) }
                        .thenByDescending { it.first.optDouble("volume_ratio", 0.0) }
                )
                // Market view counts exchange trading pairs separately (e.g. BTC/USDT on each exchange).
                // Keep up to 2000 Bybit trading pairs.
                val ranked = rankedAll.take(2000)
                fun moveValue(coin: JSONObject): Double {
                    return coin.optDouble("change_24h_pct",
                        coin.optDouble("price_change_percent_24h", coin.optDouble("change_24h", 0.0)))
                }
                if (selectedTab == "HOME") {
                    val remote = serverPaperState
                    val totalBalance = remote?.optDouble("equity_usdt", Double.NaN) ?: Double.NaN
                    val availableCash = remote?.optDouble("cash_usdt", Double.NaN) ?: Double.NaN
                    val profit = remote?.optDouble("profit_usdt", Double.NaN) ?: Double.NaN
                    val loss = remote?.optDouble("loss_usdt", Double.NaN) ?: Double.NaN
                    val holdings = remote?.optJSONArray("open_positions")?.length()
                    fun accountAmount(value: Double): String =
                        if (value.isFinite()) "$" + formatNumber(value, 2) else "—"
                    val rows = listOf(
                        listOf("ОБЩИЙ БАЛАНС" to accountAmount(totalBalance),
                            "ОСТАТОК СРЕДСТВ" to accountAmount(availableCash)),
                        listOf("ПРИБЫЛЬ" to (if (profit.isFinite()) "+$" + formatNumber(profit, 2) else "—"),
                            "УБЫТОК" to (if (loss.isFinite()) "-$" + formatNumber(kotlin.math.abs(loss), 2) else "—")),
                        listOf("ОТКРЫТЫХ ПОЗИЦИЙ" to (holdings?.let { "$it / 10" } ?: "—"))
                    )
                    rows.forEach { rowItems ->
                        val stats = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) }
                        }
                        rowItems.forEach { item ->
                            val tile = LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(10), dp(10), dp(10), dp(10))
                                background = rounded(Color.rgb(24, 34, 68), 13)
                                layoutParams = LinearLayout.LayoutParams(0, dp(66), 1f).apply {
                                    marginEnd = dp(7)
                                }
                            }
                            tile.addView(label(item.first, 9f, muted, true))
                            val valueColor = when (item.first) {
                                "ПРИБЫЛЬ" -> Color.rgb(20, 190, 115)
                                "УБЫТОК" -> Color.rgb(235, 85, 85)
                                else -> dark
                            }
                            tile.addView(label(item.second, 16f, valueColor, true))
                            stats.addView(tile)
                        }
                        if (rowItems.size == 1) {
                            val spacer = android.view.View(context)
                            stats.addView(spacer, LinearLayout.LayoutParams(0, dp(66), 1f))
                        }
                        content.addView(stats)
                    }
                    content.addView(label("● РЫНОК LIVE", 17f, Color.rgb(20, 220, 110), true))
                    content.addView(label("ТОП-3 ЛУЧШИХ РЕЗУЛЬТАТА", 16f, dark, true))
                }
                if (selectedTab == "MARKET") {
                    if (loadingCount > 0) {
                        content.addView(label("Обновление рынка… показываем последние полученные данные.", 11f, muted))
                    }
                    val allScannedAssets = ranked.map { it.first }
                    val totalScanned = allScannedAssets.size
                    val gainers = allScannedAssets.count { moveValue(it) > 0.0 }
                    val losers = allScannedAssets.count { moveValue(it) < 0.0 }
                    val breadth = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(dp(10), dp(12), dp(10), dp(12))
                        background = rounded(Color.rgb(20, 30, 62), 13)
                    }
                    listOf("Всего" to totalScanned.toString(),
                        "Рост ↑" to gainers.toString(),
                        "Падение ↓" to losers.toString()).forEachIndexed { index, item ->
                        val cell = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                        }
                        cell.addView(label(item.first, 11f, muted, true))
                        cell.addView(label(item.second, 20f,
                            when (index) { 1 -> Color.rgb(25, 220, 125); 2 -> Color.rgb(245, 75, 95); else -> Color.WHITE }, true))
                        breadth.addView(cell)
                    }
                    content.addView(breadth)
                    content.addView(label("Автоматическое обновление каждые 60 секунд", 11f, muted))
                    val exchangeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    listOf("ALL" to "Все", "Bybit" to "Bybit").forEach { (key, title) ->
                        val filter = Button(context).apply {
                            text = title
                            textSize = 10f
                            buttonStyle(this, if (marketExchangeFilter == key) purple else Color.rgb(28, 38, 69))
                            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(3) }
                            setOnClickListener { marketExchangeFilter = key; render() }
                        }
                        exchangeRow.addView(filter)
                    }
                    content.addView(exchangeRow)
                    val moveRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    listOf("ALL" to "Все", "UP" to "Рост ↑", "DOWN" to "Падение ↓").forEach { (key, title) ->
                        val filter = Button(context).apply {
                            text = title
                            textSize = 11f
                            buttonStyle(this, if (marketMoveFilter == key) blue else Color.rgb(28, 38, 69))
                            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(4) }
                            setOnClickListener { marketMoveFilter = key; render() }
                        }
                        moveRow.addView(filter)
                    }
                    content.addView(moveRow)
                    content.addView(label("ПАРА / БИРЖА        ЦЕНА          24 Ч.       ОЦЕНКА", 10f, muted, true))
                }
                var shown = when (selectedTab) { "HOME" -> ranked.take(3); "ANALYSIS" -> ranked.take(30); else -> ranked }
                if (selectedTab == "MARKET") {
                    val marketSource = if (marketExchangeFilter == "ALL") ranked else rankedAll
                    shown = marketSource.filter { (_, ex) ->
                        marketExchangeFilter == "ALL" || ex.exchange.equals(marketExchangeFilter, true)
                    }.filter { (coin, _) ->
                        when (marketMoveFilter) { "UP" -> moveValue(coin) > 0; "DOWN" -> moveValue(coin) < 0; else -> true }
                    }.sortedByDescending { (coin, _) -> if (marketMoveFilter == "DOWN") -moveValue(coin) else moveValue(coin) }
                }
                if (shown.isEmpty()) content.addView(label("Нет доступных результатов. Проверьте соединение.", 14f, muted))
                shown.forEach { (coin, exchange) -> coinCard(coin, exchange.exchange, exchange, maxRisk) }
                if (selectedTab == "HOME") {
                    val remote = serverPaperState
                    val paper = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(14), dp(14), dp(14), dp(14))
                        background = rounded(Color.rgb(13, 25, 55), 16)
                    }
                    val paperTitle = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                    }
                    paperTitle.addView(label("▣  PAPER TRADING", 16f, Color.WHITE, true),
                        LinearLayout.LayoutParams(0, -2, 1f))
                    val enabled = remote?.optBoolean("enabled", false) ?: false
                    paperTitle.addView(label(
                        if (enabled) "● АВТО-ТОРГОВЛЯ: АКТИВНА" else "● АВТО-ТОРГОВЛЯ: ОСТАНОВЛЕНА",
                        9f, if (enabled) Color.rgb(20, 220, 120) else muted, true
                    ))
                    paper.addView(paperTitle)
                    // Balance, available cash, profit and loss are shown once in the unified HOME summary above.
                    // Avoid a second independently refreshed snapshot in the PAPER card.
                    val controls = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    val scanButton = Button(context).apply {
                        text = "Сканировать"
                        textSize = 10f
                        buttonStyle(this, blue)
                        layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(5) }
                        setOnClickListener { refresh.performClick() }
                    }
                    val stopButton = Button(context).apply {
                        text = if (enabled) "Экстренный стоп" else "Запустить авто"
                        textSize = 10f
                        buttonStyle(this, if (enabled) Color.rgb(195, 25, 48) else Color.rgb(20, 145, 90))
                        layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                        isEnabled = remote != null && !serverPaperLoading &&
                            (enabled || remote.optBoolean("storage_persistent_configured", false))
                        setOnClickListener { togglePaperServer(!enabled) }
                    }
                    controls.addView(scanButton)
                    controls.addView(stopButton)
                    paper.addView(controls)
                    val positions = remote?.optJSONArray("open_positions") ?: JSONArray()
                    for (i in 0 until positions.length()) {
                        val p = positions.optJSONObject(i) ?: continue
                        paper.addView(label(
                            p.optString("symbol") + " • " + p.optString("exchange") +
                                " • P/L " + formatNumber(p.optDouble("unrealized_pnl_usdt"), 2) + " USDT",
                            11f, dark, true
                        ))
                    }
                    content.addView(paper)                }
                content.addView(label(
                    "Bybit: ${if (y.error == null) y.assets.size.toString() else "ошибка"}",
                    12f, muted
                ))
                listOf(y).filter { it.error != null }.forEach { failed ->
                    content.addView(label("${failed.exchange}: ${failed.error}", 11f, Color.rgb(245, 95, 95)))
                }
                listOf(y).filter { it.error == null && it.assets.isEmpty() }.forEach { empty ->
                    content.addView(label("${empty.exchange}: сервер ответил, но список assets пуст.", 11f, Color.rgb(230, 170, 65)))
                }
            } else {
                val result = y
                content.addView(label(
                    "Источник: ${result.source}\nПроверено пар: ${result.scanned} • Подходящих Spot-пар: ${result.eligible}\nBTC market state: ${result.btcState}",
                    12f, muted
                ))
                if (result.error != null) {
                    content.addView(label("Ошибка загрузки: ${result.error}", 14f, Color.RED))
                } else if (result.assets.isEmpty()) {
                    content.addView(label("Кандидаты не найдены.", 14f, muted))
                } else {
                    result.assets.sortedByDescending { it.optInt("score", 0) }
                        .forEach { coinCard(it, result.exchange, result, maxRisk) }
                }
            }
            }
            }
        }

        refreshLiveMarket = {
            if (!liveMarketLoading) {
                liveMarketLoading = true
                liveMarketError = null
                render()
                Thread {
                    var rows: List<JSONObject> = emptyList()
                    var totalPairs = 0
                    var risingPairs = 0
                    var fallingPairs = 0
                    var unchangedPairs = 0
                    var error: String? = null
                    try {
                        val connection = URL("https://api.bybit.com/v5/market/tickers?category=spot").openConnection() as HttpURLConnection
                        val json = try {
                            connection.requestMethod = "GET"
                            connection.connectTimeout = 15000
                            connection.readTimeout = 20000
                            connection.setRequestProperty("Accept", "application/json")
                            if (connection.responseCode !in 200..299) throw Exception("HTTP ${connection.responseCode}")
                            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        } finally {
                            connection.disconnect()
                        }
                        if (json.optInt("retCode", -1) != 0) throw Exception(json.optString("retMsg", "Bybit API error"))
                        val list = json.optJSONObject("result")?.optJSONArray("list") ?: JSONArray()
                        val allUsdtPairs = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                            .filter { it.optString("symbol").endsWith("USDT") }
                        totalPairs = allUsdtPairs.size
                        allUsdtPairs.forEach { ticker ->
                            val change = ticker.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0
                            when {
                                change > 0.0 -> risingPairs++
                                change < 0.0 -> fallingPairs++
                                else -> unchangedPairs++
                            }
                        }
                        rows = allUsdtPairs
                            .sortedByDescending { it.optString("turnover24h", "0").toDoubleOrNull() ?: 0.0 }
                    } catch (e: Exception) {
                        error = e.message ?: "Ошибка соединения с Bybit"
                    }
                    Handler(Looper.getMainLooper()).post {
                        if (rows.isNotEmpty()) {
                            liveMarketTickers = rows
                            liveMarketTotalPairs = totalPairs
                            liveMarketRisingPairs = risingPairs
                            liveMarketFallingPairs = fallingPairs
                            liveMarketUnchangedPairs = unchangedPairs
                            liveMarketUpdatedAt = System.currentTimeMillis()
                        }
                        liveMarketError = error
                        liveMarketLoading = false
                        render()
                    }
                }.start()
            }
        }

        fun fetchExchange(exchange: String, address: String, done: (ExchangeResult) -> Unit) {
            Thread {
                val result = try {
                    var raw: String? = null
                    var lastError: String? = null
                    for (attempt in 0 until 3) {
                        val connection = URL(address).openConnection() as HttpURLConnection
                        try {
                            connection.requestMethod = "GET"
                            connection.connectTimeout = 45000
                            connection.readTimeout = 90000
                            connection.setRequestProperty("Accept", "application/json")
                            connection.setRequestProperty("User-Agent", "HAN-INVEST-Android/2.5")
                            val code = connection.responseCode
                            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
                            if (code in 200..299) {
                                raw = body
                                lastError = null
                                break
                            }
                            lastError = "HTTP $code: " + body.take(240)
                            if (code !in listOf(429, 500, 502, 503, 504) || attempt == 2) break
                        } finally {
                            connection.disconnect()
                        }
                        Thread.sleep(1500L * (attempt + 1))
                    }
                    if (raw == null) throw Exception(lastError ?: "Bybit API временно недоступен")
                    val json = JSONObject(raw!!)
                    val array = json.optJSONArray("assets") ?: JSONArray()
                    val list = (0 until array.length()).map { array.getJSONObject(it) }
                    val btc = json.optJSONObject("btc_market_filter")
                    val source = json.optString("source", "Bybit public market data")
                    ExchangeResult(
                        exchange, source, json.optInt("scanned", list.size),
                        json.optInt("eligible_pairs", 0),
                        btc?.optString("market_state", "UNKNOWN") ?: "UNKNOWN",
                        btc?.optBoolean("available", false) ?: false,
                        list
                    )
                } catch (e: Exception) {
                    ExchangeResult(exchange, "Недоступен", 0, 0, "UNKNOWN", false, emptyList(),
                        e.message ?: "Ошибка сети")
                }
                Handler(Looper.getMainLooper()).post { done(result) }
            }.start()
        }

        fun fetchMarketContext() {
            Thread {
                val result = try {
                    val connection = URL("https://han-invest-api-test.onrender.com/api/v1/crypto/market-context").openConnection() as HttpURLConnection
                    try {
                        connection.requestMethod = "GET"
                        connection.connectTimeout = 25000
                        connection.readTimeout = 35000
                        connection.setRequestProperty("Accept", "application/json")
                        if (connection.responseCode !in 200..299) throw Exception("HTTP ${connection.responseCode}")
                        JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    } finally {
                        connection.disconnect()
                    }
                } catch (_: Exception) {
                    null
                }
                Handler(Looper.getMainLooper()).post {
                    marketContext = result
                    render()
                }
            }.start()
        }

        refreshPaperServer = {
            if (!serverPaperLoading) {
                serverPaperLoading = true
                serverPaperError = null
                render()
                Thread {
                    var state: JSONObject? = null
                    var error: String? = null
                    try {
                        val connection = URL("https://han-invest-api-test.onrender.com/api/v1/futures/paper/state")
                            .openConnection() as HttpURLConnection
                        try {
                            connection.requestMethod = "GET"
                            connection.connectTimeout = 15000
                            connection.readTimeout = 20000
                            connection.setRequestProperty("Accept", "application/json")
                            val code = connection.responseCode
                            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                            val raw = stream?.bufferedReader()?.use { it.readText() } ?: ""
                            if (code !in 200..299) throw Exception("HTTP $code: $raw")
                            val payload = JSONObject(raw)
                            val account = payload.optJSONObject("account")
                                ?: throw Exception("Futures PAPER account data is missing")
                            val positions = payload.optJSONArray("open_positions") ?: JSONArray()
                            val normalizedPositions = JSONArray()
                            var positionValue = 0.0
                            for (i in 0 until positions.length()) {
                                val position = positions.optJSONObject(i) ?: continue
                                positionValue += position.optDouble("notional_usdt", 0.0)
                                normalizedPositions.put(JSONObject(position.toString())
                                    .put("exchange", "BYBIT FUTURES")
                                    .put("direction", "LONG")
                                    .put("last_price", position.optDouble("mark_price", 0.0)))
                            }
                            val recent = payload.optJSONArray("recent_trades") ?: JSONArray()
                            val normalizedHistory = JSONArray()
                            for (i in 0 until recent.length()) {
                                val trade = recent.optJSONObject(i) ?: continue
                                val event = trade.optString("event_type")
                                normalizedHistory.put(JSONObject(trade.toString())
                                    .put("side", when (event) {
                                        "OPEN" -> "BUY"
                                        "CLOSE" -> "SELL"
                                        else -> event
                                    })
                                    .put("exchange", "BYBIT FUTURES")
                                    .put("closed_at", if (event == "CLOSE") trade.optString("created_at") else "")
                                    .put("close_reason_label", trade.optString("reason")))
                            }
                            val netPnl = account.optDouble("realized_pnl_usdt", 0.0) +
                                account.optDouble("unrealized_pnl_usdt", 0.0)
                            state = JSONObject()
                                .put("mode", "FUTURES_PAPER")
                                .put("enabled", payload.optBoolean("enabled", false))
                                .put("real_orders_enabled", false)
                                .put("storage_persistent_configured", payload.optBoolean("worker_configured", false))
                                .put("cash_usdt", account.optDouble("cash_balance_usdt", 0.0))
                                .put("equity_usdt", account.optDouble("equity_usdt", 0.0))
                                .put("holdings_value_usdt", positionValue)
                                .put("profit_usdt", kotlin.math.max(netPnl, 0.0))
                                .put("loss_usdt", kotlin.math.max(-netPnl, 0.0))
                                .put("net_pnl_usdt", netPnl)
                                .put("open_positions", normalizedPositions)
                                .put("history", normalizedHistory)
                                .put("last_scan_at", account.optString("updated_at", ""))
                        } finally {
                            connection.disconnect()
                        }
                    } catch (e: Exception) {
                        error = e.message ?: "Ошибка соединения"
                    }
                    Handler(Looper.getMainLooper()).post {
                        serverPaperState = state
                        serverPaperError = error
                        serverPaperLoading = false
                        render()
                    }
                }.start()
            }
        }

        togglePaperServer = { enable ->
            if (!serverPaperLoading) {
                serverPaperLoading = true
                serverPaperError = null
                render()
                Thread {
                    var state: JSONObject? = null
                    var error: String? = null
                    try {
                        val action = if (enable) "enable" else "disable"
                        val connection = URL("https://han-invest-api-test.onrender.com/api/v1/paper/$action")
                            .openConnection() as HttpURLConnection
                        try {
                            connection.requestMethod = "POST"
                            connection.connectTimeout = 15000
                            connection.readTimeout = 20000
                            connection.setRequestProperty("Accept", "application/json")
                            val code = connection.responseCode
                            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                            val raw = stream?.bufferedReader()?.use { it.readText() } ?: ""
                            if (code !in 200..299) throw Exception("HTTP $code: $raw")
                            state = JSONObject(raw)
                        } finally {
                            connection.disconnect()
                        }
                    } catch (e: Exception) {
                        error = e.message ?: "Ошибка соединения"
                    }
                    Handler(Looper.getMainLooper()).post {
                        serverPaperState = state ?: serverPaperState
                        serverPaperError = error
                        serverPaperLoading = false
                        render()
                    }
                }.start()
            }
        }

        fun loadAll() {
            capital = capitalInput.text.toString().trim().toDoubleOrNull() ?: 0.0
            risk = riskInput.text.toString().trim().toDoubleOrNull() ?: 0.0
            if (capital <= 0.0) {
                capitalInput.error = "Введите капитал больше нуля"
                return
            }
            if (risk !in 0.1..5.0) {
                riskInput.error = "Допустимый риск: от 0,1% до 5%"
                return
            }
            // Keep the last successful snapshot visible while the next refresh is running.
            marketContext = null
            fetchMarketContext()
            loadingCount = 1
            status.text = "Загружаем данные Bybit..."
            render()
            fetchExchange("Bybit",
                "https://han-invest-api-test.onrender.com/api/v1/crypto/bybit/analysis-latest?capital_usdt=$capital&risk_pct=$risk") {
                bybit = it
                loadingCount--
                status.text = "Данные Bybit обновлены."
                render()
            }
        }

        refresh.setOnClickListener { loadAll() }
        section.addView(label(
            "Рынок и PAPER-баланс обновляются каждые 60 секунд; серверная виртуальная торговля работает независимо от открытого экрана.",
            11f, muted
        ))
        val handler = Handler(Looper.getMainLooper())
        val task = object : Runnable {
            override fun run() {
                if (!section.isAttachedToWindow) return
                loadAll()
                if (selectedTab == "MARKET") refreshLiveMarket()
                if (selectedTab == "HOME" || selectedTab == "PAPER" || selectedTab == "HISTORY") {
                    refreshPaperServer()
                }
                handler.postDelayed(this, 60L * 1000L)
            }
        }
        section.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                handler.removeCallbacks(task)
                handler.postDelayed(task, 60L * 1000L)
            }
            override fun onViewDetachedFromWindow(view: View) {
                handler.removeCallbacks(task)
            }
        })
        loadAll()
        refreshPaperServer()
        return section
    }
}