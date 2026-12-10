package com.haninvest.app

import android.content.Context
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.Button
import android.widget.EditText
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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

    private fun postPaperCommand(path: String, body: JSONObject = JSONObject()): JSONObject {
        val connection = URL("https://han-invest-api-test.onrender.com/api/v1/futures/paper/$path")
            .openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 20000
            connection.doOutput = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw Exception("HTTP $code: $raw")
            return JSONObject(raw)
        } finally { connection.disconnect() }
    }


    private data class BybitCandle(
        val open: Double, val high: Double, val low: Double,
        val close: Double, val volume: Double
    )

    private fun showBybitChart(symbol: String) {
        val dialog = android.app.Dialog(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(Color.rgb(8, 12, 30))
        }
        var selectedSymbol = symbol.uppercase(Locale.US)
        var selectedCategory = "linear"
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val title = label("$selectedSymbol • BYBIT FUTURES", 17f, dark, true)
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val close = TextView(context).apply {
            text = "✕"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(4), dp(4), dp(4))
        }
        header.addView(close)
        root.addView(header)

        val marketRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val spotButton = Button(context).apply { text = "SPOT"; textSize = 12f; minWidth = 0 }
        val futuresButton = Button(context).apply { text = "FUTURES"; textSize = 12f; minWidth = 0 }
        val searchButton = Button(context).apply { text = "⌕ Поиск пары"; textSize = 12f; minWidth = 0 }
        marketRow.addView(spotButton, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
        marketRow.addView(futuresButton, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
        marketRow.addView(searchButton, LinearLayout.LayoutParams(0, dp(42), 1.3f))
        root.addView(marketRow)

        val priceLabel = label("Загрузка свечей Bybit…", 13f, muted, true)
        root.addView(priceLabel)
        val intervals = listOf("1 мин" to "1", "5 мин" to "5", "30 мин" to "30",
            "1 час" to "60", "1 день" to "D", "1 неделя" to "W")
        val intervalRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(intervalRow)
        val candles = mutableListOf<BybitCandle>()
        var zoomFactor = 1f
        var panOffset = 0
        var lastTouchX = 0f
        val chart = object : View(context) {
            private val scaleDetector = ScaleGestureDetector(context,
                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                        zoomFactor = (zoomFactor * detector.scaleFactor).coerceIn(1f, 6f)
                        invalidate()
                        return true
                    }
                })
            override fun onTouchEvent(event: MotionEvent): Boolean {
                scaleDetector.onTouchEvent(event)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> lastTouchX = event.x
                    MotionEvent.ACTION_MOVE -> if (!scaleDetector.isInProgress && zoomFactor > 1f) {
                        val visible = (candles.size / zoomFactor).toInt().coerceIn(1, candles.size.coerceAtLeast(1))
                        panOffset = (panOffset + ((event.x - lastTouchX) / dp(8).toFloat()).toInt())
                            .coerceIn(0, (candles.size - visible).coerceAtLeast(0))
                        lastTouchX = event.x
                        invalidate()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> performClick()
                }
                return true
            }
            override fun performClick(): Boolean { super.performClick(); return true }
            private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(42, 51, 78); strokeWidth = dp(1).toFloat()
            }
            private val upPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 190, 115); style = Paint.Style.FILL }
            private val downPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(235, 75, 90); style = Paint.Style.FILL }
            private val wickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1).toFloat() }
            private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(158, 169, 197); textSize = dp(10).toFloat()
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val left = dp(8).toFloat()
                val right = width - dp(58).toFloat()
                val top = dp(18).toFloat()
                val bottom = height * 0.72f
                val volTop = height * 0.79f
                val volBottom = height - dp(20).toFloat()
                for (i in 0..4) {
                    val y = top + (bottom - top) * i / 4f
                    canvas.drawLine(left, y, right, y, gridPaint)
                }
                if (candles.isEmpty()) {
                    canvas.drawText("Нет данных свечей", left + dp(12), height / 2f, textPaint)
                    return
                }
                val visibleCount = (candles.size / zoomFactor).toInt().coerceIn(1, candles.size)
                val startIndex = (candles.size - visibleCount - panOffset).coerceIn(0, candles.size - visibleCount)
                val visibleCandles = candles.subList(startIndex, startIndex + visibleCount)
                val minPrice = visibleCandles.minOf { it.low }
                val maxPrice = visibleCandles.maxOf { it.high }
                val range = (maxPrice - minPrice).takeIf { it > 0.0 } ?: (maxPrice * 0.001).coerceAtLeast(0.00000001)
                val maxVolume = visibleCandles.maxOf { it.volume }.coerceAtLeast(0.00000001)
                val slot = (right - left) / visibleCandles.size
                val bodyWidth = (slot * 0.66f).coerceAtLeast(dp(2).toFloat())
                visibleCandles.forEachIndexed { index, candle ->
                    val x = left + slot * (index + 0.5f)
                    fun yFor(value: Double) = bottom - ((value - minPrice) / range).toFloat() * (bottom - top)
                    val rising = candle.close >= candle.open
                    val paint = if (rising) upPaint else downPaint
                    wickPaint.color = paint.color
                    canvas.drawLine(x, yFor(candle.high), x, yFor(candle.low), wickPaint)
                    val y1 = yFor(maxOf(candle.open, candle.close))
                    val y2 = yFor(minOf(candle.open, candle.close))
                    canvas.drawRect(x - bodyWidth / 2, y1, x + bodyWidth / 2,
                        maxOf(y2, y1 + dp(1)), paint)
                    val vh = ((candle.volume / maxVolume) * (volBottom - volTop)).toFloat()
                    canvas.drawRect(x - bodyWidth / 2, volBottom - vh, x + bodyWidth / 2,
                        volBottom, paint)
                }
                canvas.drawText(formatNumber(maxPrice, 6), right + dp(4), top + dp(4), textPaint)
                canvas.drawText(formatNumber(minPrice, 6), right + dp(4), bottom, textPaint)
                canvas.drawText("VOL", left, volTop - dp(4), textPaint)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            setBackgroundColor(Color.rgb(8, 12, 30))
        }
        root.addView(chart)
        var selectedInterval = "5"
        var lastPrice = 0.0
        val liveHandler = Handler(Looper.getMainLooper())
        val liveTask = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val pair = selectedSymbol
                val category = selectedCategory
                Thread {
                    var price = 0.0
                    try {
                        val url = URL("https://api.bybit.com/v5/market/tickers?category=" + category + "&symbol=" + pair)
                        val connection = url.openConnection() as HttpURLConnection
                        val json = try {
                            connection.connectTimeout = 5000
                            connection.readTimeout = 5000
                            connection.setRequestProperty("Cache-Control", "no-cache")
                            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        } finally { connection.disconnect() }
                        if (json.optInt("retCode", -1) == 0) {
                            val items = json.optJSONObject("result")?.optJSONArray("list")
                            price = items?.optJSONObject(0)?.optString("lastPrice")?.toDoubleOrNull() ?: 0.0
                        }
                    } catch (_: Exception) {}
                    if (price > 0.0) Handler(Looper.getMainLooper()).post {
                        if (!dialog.isShowing || pair != selectedSymbol || category != selectedCategory) return@post
                        lastPrice = price
                        if (candles.isNotEmpty()) {
                            val last = candles.last()
                            candles[candles.lastIndex] = last.copy(high = maxOf(last.high, price), low = minOf(last.low, price), close = price)
                            priceLabel.text = "LIVE • " + formatNumber(price, 8) + " • Bybit"
                            chart.invalidate()
                        }
                    }
                }.start()
                liveHandler.postDelayed(this, 2000L)
            }
        }

        fun loadCandles(interval: String) {
            selectedInterval = interval
            zoomFactor = 1f
            panOffset = 0
            candles.clear()
            chart.invalidate()
            priceLabel.text = "Загрузка свечей Bybit…"
            intervalRow.removeAllViews()
            intervals.forEach { (caption, value) ->
                val button = Button(context).apply {
                    text = caption
                    textSize = 9f
                    minWidth = 0
                    setPadding(dp(2), 0, dp(2), 0)
                    buttonStyle(this, if (value == selectedInterval) blue else Color.rgb(28, 38, 69))
                    layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(2) }
                    setOnClickListener { loadCandles(value) }
                }
                intervalRow.addView(button)
            }
            val requestSymbol = selectedSymbol
            val requestCategory = selectedCategory
            Thread {
                var loaded = emptyList<BybitCandle>()
                var latest = "—"
                var error: String? = null
                try {
                    val url = URL("https://api.bybit.com/v5/market/kline?category=$requestCategory&symbol=$requestSymbol&interval=$interval&limit=120")
                    val connection = url.openConnection() as HttpURLConnection
                    val json = try {
                        connection.requestMethod = "GET"
                        connection.connectTimeout = 15000
                        connection.readTimeout = 20000
                        connection.setRequestProperty("Accept", "application/json")
                        if (connection.responseCode !in 200..299) throw Exception("HTTP ${connection.responseCode}")
                        JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    } finally { connection.disconnect() }
                    if (json.optInt("retCode", -1) != 0) throw Exception(json.optString("retMsg", "Bybit API error"))
                    val rows = json.optJSONObject("result")?.optJSONArray("list") ?: JSONArray()
                    loaded = (0 until rows.length()).mapNotNull { i ->
                        val row = rows.optJSONArray(i) ?: return@mapNotNull null
                        if (row.length() < 6) return@mapNotNull null
                        BybitCandle(row.optString(1).toDoubleOrNull() ?: return@mapNotNull null,
                            row.optString(2).toDoubleOrNull() ?: return@mapNotNull null,
                            row.optString(3).toDoubleOrNull() ?: return@mapNotNull null,
                            row.optString(4).toDoubleOrNull() ?: return@mapNotNull null,
                            row.optString(5).toDoubleOrNull() ?: 0.0)
                    }.reversed()
                    latest = loaded.lastOrNull()?.let { formatNumber(it.close, 8) } ?: "—"
                } catch (e: Exception) { error = e.message ?: "Ошибка загрузки" }
                Handler(Looper.getMainLooper()).post {
                    if (!dialog.isShowing || requestSymbol != selectedSymbol || requestCategory != selectedCategory || interval != selectedInterval) return@post
                    candles.clear()
                    candles.addAll(loaded)
                    if (lastPrice > 0.0 && candles.isNotEmpty()) {
                        val last = candles.last()
                        candles[candles.lastIndex] = last.copy(high = maxOf(last.high, lastPrice), low = minOf(last.low, lastPrice), close = lastPrice)
                    }
                    priceLabel.text = if (error == null) "LIVE • " + formatNumber(lastPrice.takeIf { it > 0.0 } ?: loaded.lastOrNull()?.close ?: 0.0, 8) + " • Свечей: " + loaded.size
                        else "Ошибка Bybit: " + error
                    chart.invalidate()
                }
            }.start()
        }

        fun updateMarketButtons() {
            buttonStyle(spotButton, if (selectedCategory == "spot") blue else Color.rgb(28, 38, 69))
            buttonStyle(futuresButton, if (selectedCategory == "linear") blue else Color.rgb(28, 38, 69))
            title.text = "$selectedSymbol • BYBIT ${if (selectedCategory == "spot") "SPOT" else "FUTURES"}"
        }
        spotButton.setOnClickListener {
            selectedCategory = "spot"
            lastPrice = 0.0
            updateMarketButtons()
            loadCandles(selectedInterval)
        }
        futuresButton.setOnClickListener {
            selectedCategory = "linear"
            lastPrice = 0.0
            updateMarketButtons()
            loadCandles(selectedInterval)
        }

        searchButton.setOnClickListener {
            val searchDialog = android.app.Dialog(context)
            val searchRoot = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(14), dp(14), dp(14))
                setBackgroundColor(Color.rgb(13, 21, 45))
            }
            searchRoot.addView(label("Выбрать торговую пару • ${if (selectedCategory == "spot") "SPOT" else "FUTURES"}", 17f, dark, true))
            val query = EditText(context).apply {
                hint = "Поиск BTCUSDT, ETHUSDT…"
                setHintTextColor(muted)
                setTextColor(Color.WHITE)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                setSingleLine(true)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = rounded(Color.rgb(28, 38, 69), 10)
            }
            searchRoot.addView(query, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(10) })
            val status = label("Загружаем пары Bybit…", 12f, muted)
            searchRoot.addView(status)
            val scroll = ScrollView(context)
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            scroll.addView(list)
            searchRoot.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            searchDialog.setContentView(searchRoot)
            searchDialog.show()
            searchDialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            searchDialog.window?.setLayout(-1, dp(620))

            var symbols = emptyList<String>()
            fun renderSymbols(filter: String) {
                list.removeAllViews()
                val normalizedFilter = filter.uppercase(Locale.US).replace("/", "").replace("-", "").replace(" ", "")
                val matches = symbols.filter { it.contains(normalizedFilter) }.take(150)
                matches.forEach { pair ->
                    val item = TextView(context).apply {
                        text = pair
                        textSize = 15f
                        setTextColor(dark)
                        setPadding(dp(12), dp(12), dp(12), dp(12))
                        setOnClickListener {
                            selectedSymbol = pair
                            lastPrice = 0.0
                            title.text = "$selectedSymbol • BYBIT ${if (selectedCategory == "spot") "SPOT" else "FUTURES"}"
                            searchDialog.dismiss()
                            loadCandles(selectedInterval)
                        }
                    }
                    list.addView(item)
                    list.addView(View(context).apply { setBackgroundColor(Color.rgb(42, 51, 78)); layoutParams = LinearLayout.LayoutParams(-1, dp(1)) })
                }
                status.text = if (symbols.isEmpty()) "Пары не загружены" else "Найдено: ${matches.size} • Всего пар: ${symbols.size}"
            }
            query.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { renderSymbols(s?.toString().orEmpty()) }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
            val categoryForSearch = selectedCategory
            Thread {
                try {
                    val url = URL("https://api.bybit.com/v5/market/tickers?category=$categoryForSearch")
                    val connection = url.openConnection() as HttpURLConnection
                    val json = try {
                        connection.connectTimeout = 15000
                        connection.readTimeout = 20000
                        if (connection.responseCode !in 200..299) throw Exception("HTTP ${connection.responseCode}")
                        JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    } finally { connection.disconnect() }
                    if (json.optInt("retCode", -1) != 0) throw Exception(json.optString("retMsg", "Bybit API error"))
                    val rows = json.optJSONObject("result")?.optJSONArray("list") ?: JSONArray()
                    symbols = (0 until rows.length()).mapNotNull { i ->
                        val row = rows.optJSONObject(i) ?: return@mapNotNull null
                        val pair = row.optString("symbol")
                        // Bybit /v5/market/tickers returns ticker fields, not quoteCoin.
                        // Include every symbol returned for the selected Bybit market category.
                        if (pair.isNotBlank()) pair else null
                    }.sorted()
                    Handler(Looper.getMainLooper()).post {
                        if (!searchDialog.isShowing) return@post
                        renderSymbols(query.text.toString())
                    }
                } catch (e: Exception) {
                    Handler(Looper.getMainLooper()).post { if (searchDialog.isShowing) status.text = "Ошибка загрузки пар: ${e.message}" }
                }
            }.start()
        }

        close.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { liveHandler.removeCallbacks(liveTask) }
        updateMarketButtons()
        loadCandles(selectedInterval)
        liveHandler.postDelayed(liveTask, 1000L)
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(-1, -1)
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
            "Фьючерсный PAPER: LONG, риск рассчитывается сервером с учётом плеча и ликвидации.",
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
        paperPrefs.edit().clear().apply()
        var paperCash = paperPrefs.getFloat("cash_usdt", 1000f).toDouble()
        var paperPositions = try { JSONObject(paperPrefs.getString("positions", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        var paperHistory = try { JSONArray(paperPrefs.getString("history", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        var serverPaperState: JSONObject? = null
        var serverPaperError: String? = null
        var serverPaperLoading = false
        lateinit var refreshPaperServer: () -> Unit
        fun emergencyStopWithConfirmation() {
            AlertDialog.Builder(context)
                .setTitle("Экстренная остановка")
                .setMessage("Остановить новые автоматические входы? Открытые PAPER-позиции останутся под контролем Stop Loss и Take Profit.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Остановить") { _, _ ->
                    Thread {
                        try {
                            postPaperCommand("emergency-stop")
                            Handler(Looper.getMainLooper()).post {
                                refreshPaperServer()
                                android.widget.Toast.makeText(context, "Автоматические входы остановлены", android.widget.Toast.LENGTH_LONG).show()
                            }
                        } catch (e: Exception) {
                            Handler(Looper.getMainLooper()).post {
                                android.widget.Toast.makeText(context, "Не удалось остановить: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                    }.start()
                }.show()
        }
        fun sellPaperPositionWithConfirmation(positionId: String, symbol: String) {
            AlertDialog.Builder(context)
                .setTitle("Продать $symbol?")
                .setMessage("Закрыть эту виртуальную PAPER-позицию по текущей mark-цене Bybit? Будут учтены комиссии и funding.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Подтвердить продажу") { _, _ ->
                    Thread {
                        try {
                            val result = postPaperCommand("close", JSONObject().put("position_id", positionId))
                            val pnl = result.optDouble("realized_pnl_usdt", 0.0)
                            Handler(Looper.getMainLooper()).post {
                                refreshPaperServer()
                                android.widget.Toast.makeText(context, "Позиция $symbol закрыта • P/L ${formatNumber(pnl, 3)} USDT", android.widget.Toast.LENGTH_LONG).show()
                            }
                        } catch (e: Exception) {
                            Handler(Looper.getMainLooper()).post {
                                android.widget.Toast.makeText(context, "Продажа не выполнена: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                                refreshPaperServer()
                            }
                        }
                    }.start()
                }.show()
        }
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
        var loadingCount = 0

        fun addTab(title: String, key: String, color: Int) {
            val b = Button(context).apply {
                text = when (key) {
                    "HOME" -> "⌂\n$title"
                    "MARKET" -> "▥\n$title"
                    "CHART" -> "⌁\n$title"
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
            val futuresCandidate = coin.optBoolean("paper_only", false)
            val signalText = if (futuresCandidate && coin.optBoolean("eligible", false)) "КАНДИДАТ FUTURES LONG"
                else if (futuresCandidate) "WATCH — условия не выполнены"
                else if (buyAllowed) "АВТОПОКУПКА: оценка 83+"
                else if (early) "EARLY BUY — наблюдение" else "WATCH — наблюдение"
            card.addView(label("$coinName ($shortSymbol)  •  $exchange", 16f, dark, true))
            card.addView(label(
                if (futuresCandidate) signalText else "Оценка: $score/100   |   Сигнал: $signalText",
                13f, if (buyAllowed || futuresCandidate) Color.rgb(20, 145, 90) else muted, true
            ))
            if (!coin.optBoolean("paper_only", false)) {
                card.addView(label(
                    "LONG: $longScore/100",
                    12f, muted, true
                ))
            } else {
                val volume = coin.optJSONObject("volume_analysis") ?: JSONObject()
                card.addView(label(
                    if (coin.optBoolean("eligible", false)) "КАНДИДАТ BYBIT FUTURES • LONG • PAPER" else "BYBIT FUTURES • НАБЛЮДЕНИЕ",
                    12f, Color.rgb(20, 190, 115), true
                ))
                card.addView(label(
                    "Оборот 24 ч.: " + formatNumber(coin.optDouble("turnover_24h_usdt"), 0) +
                        " USDT • Средний объём за 5 ч.: " + volume.optString("five_hour_average_multiple", "—") + "x",
                    12f, muted
                ))
                card.addView(label(
                    "Изменение цены за 5 ч.: " + volume.optString("growth_window_price_change_pct", "—") +
                        "% • Объём за 5 ч.: " + formatNumber(volume.optDouble("growth_window_turnover_usdt"), 0) + " USDT",
                    11f, muted
                ))
            }
            val change1h = coin.optString("change_1h_pct", "—")
            val rsi = coin.optString("rsi_14", coin.optString("rsi", "—"))
            val atrValue = coin.optString("atr_14", coin.optString("atr", "—"))
            val ema20 = coin.optString("ema20", coin.optString("ema_20", coin.optString("ma20", "—")))
            card.addView(label(
                "Цена: ${if (price.isNaN()) "—" else formatNumber(price, 8)} USDT   •   1 час: $change1h%",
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
                    dialogContent.addView(label("Изменение за 1 час: $change1h%", 14f, dark))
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
                val manualBuy = Button(context).apply {
                    text = "Купить вручную • Futures PAPER"
                    textSize = 12f
                    buttonStyle(this, Color.rgb(20, 145, 90))
                    setOnClickListener {
                        isEnabled = false
                        text = "Покупка..."
                        Thread {
                            var result: JSONObject? = null
                            var failure: String? = null
                            try {
                                result = postPaperCommand(
                                    "manual-open",
                                    JSONObject().put("symbol", symbol.uppercase(Locale.US).removeSuffix("-USDT").let {
                                        if (it.endsWith("USDT")) it else it + "USDT"
                                    })
                                )
                            } catch (e: Exception) {
                                val raw = e.message ?: "Ошибка ручной покупки"
                                failure = try {
                                    val start = raw.indexOf('{')
                                    if (start >= 0) {
                                        val payload = JSONObject(raw.substring(start))
                                        val detail = payload.opt("detail")
                                        if (detail is JSONObject) {
                                            detail.optString("reason", detail.optString("message", raw))
                                        } else if (detail is String) detail else raw
                                    } else raw
                                } catch (_: Exception) { raw }
                            }
                            Handler(Looper.getMainLooper()).post {
                                if (result != null) {
                                    android.widget.Toast.makeText(context, "Виртуальная покупка $symbol выполнена", android.widget.Toast.LENGTH_LONG).show()
                                    refreshPaperServer()
                                } else {
                                    AlertDialog.Builder(context)
                                        .setTitle("Покупка Futures PAPER не выполнена")
                                        .setMessage(failure ?: "Причина не получена от сервера.")
                                        .setPositiveButton("Понятно", null)
                                        .show()
                                }
                                render()
                            }
                        }.start()
                    }
                }
                card.addView(manualBuy)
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

        render = {
            tabs.removeAllViews()
            addTab("Главная", "HOME", purple)
            addTab("Live Market", "MARKET", blue)
            addTab("График", "CHART", purple)
            addTab("Анализ", "ANALYSIS", blue)
            addTab("PAPER", "PAPER", Color.rgb(20, 145, 90))
            addTab("История", "HISTORY", purple)
            content.removeAllViews()
            content.addView(label(
                when (selectedTab) {
                    "MARKET" -> "LIVE MARKET BYBIT"
                    "CHART" -> "ГРАФИК BYBIT — SPOT / FUTURES"
                    "ANALYSIS" -> "АНАЛИЗ — ТЕХНИЧЕСКИЕ ПОКАЗАТЕЛИ"
                    "PAPER" -> "PAPER TRADING — ВИРТУАЛЬНЫЙ СЧЁТ"
                    "HISTORY" -> "ИСТОРИЯ СДЕЛОК"
                    else -> "HAN INVEST — ГЛАВНАЯ"
                }, 17f, dark, true
            ))
            if (selectedTab == "HISTORY") {
                val remoteHistory = serverPaperState?.optJSONArray("history") ?: JSONArray()
                if (remoteHistory.length() == 0) content.addView(label("История серверных сделок пока пуста или ещё загружается.", 13f, muted))
                for (i in 0 until minOf(remoteHistory.length(), 100)) {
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
                    "Отбор: оборот 24 ч. $100 тыс.–$10 млн; медиана часового оборота за 7 дней.\n" +
                    "Всплеск: средний оборот за 5 ч. ≥5x нормы, каждый из последних 3 ч. ≥2x; окно ≥$200 тыс.\n" +
                    "Свежесть: до всплеска за 48 ч. не более 6 горячих часов; длительность всплеска ≤6 ч.\n" +
                    "Цена за окно: рост 0–25%; повторная сделка по монете запрещена 12 ч.\n" +
                    "Вход только LONG. Стоп: минимум за 5 ч. − 0,25 ATR; расстояние 2–10%, иначе пропуск.\n" +
                    "Тейк: 3 расстояния стопа; риск до 1% депозита ($100), маржа до $1 000, плечо 1–5x.\n" +
                    "Депозит $10 000; максимум 10 позиций. Сканирование 15 мин., контроль цены 30 сек.\n" +
                    "Комиссия 0,055% на вход и выход; учитываются funding и ликвидация Bybit.",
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
                    if (!serverEnabled) {
                        val enableAuto = Button(context).apply {
                            text = "ВКЛЮЧИТЬ FUTURES PAPER AUTO"
                            buttonStyle(this, Color.rgb(20, 145, 90))
                            setOnClickListener {
                                isEnabled = false
                                Thread {
                                    var error: String? = null
                                    try { postPaperCommand("enable") }
                                    catch (e: Exception) { error = e.message ?: "Ошибка включения" }
                                    Handler(Looper.getMainLooper()).post {
                                        if (error != null) serverPaperError = error
                                        refreshPaperServer()
                                        render()
                                    }
                                }.start()
                            }
                        }
                        content.addView(enableAuto)
                    }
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
                        if (persistent) "Серверный Futures worker: настроен"
                        else "Серверный Futures worker: пока не включён.",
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
                        val sellPosition = Button(context).apply {
                            text = "ПРОДАТЬ"
                            textSize = 11f
                            buttonStyle(this, Color.rgb(195, 35, 48))
                            isEnabled = !serverPaperLoading
                            setOnClickListener { sellPaperPositionWithConfirmation(p.optString("id"), symbol) }
                        }
                        content.addView(sellPosition)
                    }
                    val lastScan = remote.optString("last_scan_at", "")
                    if (lastScan.isNotBlank() && lastScan != "null") {
                        content.addView(label("Счёт обновлён: $lastScan", 10f, muted))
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
                    text = if (remoteEnabled) "ЭКСТРЕННЫЙ СТОП" else "АВТО ОСТАНОВЛЕНО"
                    buttonStyle(this, if (remoteEnabled) Color.rgb(200, 35, 45) else muted)
                    isEnabled = remoteEnabled && !serverPaperLoading
                    layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
                    setOnClickListener { emergencyStopWithConfirmation() }
                }
                serverButtons.addView(serverToggle)
                content.addView(serverButtons)
                content.addView(label(
                    "Серверный режим: Bybit USDT Futures LONG PAPER. Реальные ордера не отправляются.",
                    11f, muted
                ))
            } else if (selectedTab == "CHART") {
                content.addView(label("Отдельное окно графика Bybit", 14f, dark, true))
                content.addView(label("Выберите пару из списка или откройте поиск. SPOT и FUTURES переключаются внутри графика. PAPER остаётся только Futures.", 12f, muted))
                val choosePair = Button(context).apply {
                    text = "⌕  ПОИСК И ВЫБОР ПАРЫ"
                    buttonStyle(this, purple)
                    setOnClickListener { showBybitChart("BTCUSDT") }
                }
                content.addView(choosePair, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(10); bottomMargin = dp(10) })
                content.addView(label("Популярные пары Bybit — нажмите для графика", 13f, dark, true))
                if (liveMarketTickers.isEmpty()) content.addView(label("Загружаем список пар…", 12f, muted))
                liveMarketTickers.take(80).forEach { ticker ->
                    val pair = ticker.optString("symbol", "")
                    if (pair.isBlank()) return@forEach
                    val last = ticker.optString("lastPrice", "—")
                    val move = (ticker.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0) * 100.0
                    val item = TextView(context).apply {
                        text = "$pair     $last     " + (if (move >= 0) "+" else "") + formatNumber(move, 2) + "%   ›"
                        textSize = 13f
                        setTextColor(dark)
                        setPadding(dp(10), dp(13), dp(10), dp(13))
                        setOnClickListener { showBybitChart(pair) }
                    }
                    content.addView(item)
                    content.addView(View(context).apply { setBackgroundColor(Color.rgb(42, 51, 78)); layoutParams = LinearLayout.LayoutParams(-1, dp(1)) })
                }
            } else if (selectedTab == "MARKET") {
                content.addView(label("BYBIT FUTURES • LIVE MARKET DATA", 13f, dark, true))
                content.addView(label("Реальные рыночные котировки Bybit. Обновление каждые 60 секунд.", 11f, muted))
                if (liveMarketLoading && liveMarketTickers.isEmpty()) {
                    content.addView(label("Загружаем Live Market Bybit…", 13f, muted))
                }
                if (liveMarketTotalPairs > 0) {
                    content.addView(label("Всего пар: $liveMarketTotalPairs", 15f, dark, true))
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
                liveMarketTickers.forEach { ticker ->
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
                    }
                    card.addView(label("$symbol • BYBIT FUTURES", 15f, dark, true))
                    card.setOnClickListener { showBybitChart(symbol) }
                    card.isClickable = true
                    card.addView(label("Цена: " + formatNumber(price, 8), 13f, dark, true))
                    card.addView(label("Изменение 24 ч.: " + (if (changePct >= 0) "+" else "") + formatNumber(changePct, 2) + "%", 12f, if (changePct >= 0) Color.rgb(20, 190, 115) else Color.rgb(235, 85, 85), true))
                    card.addView(label("Оборот 24 ч.: " + formatNumber(turnover, 0), 11f, muted))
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
                        listOf("ОТКРЫТЫХ ПОЗИЦИЙ" to (holdings?.let { "$it / 20" } ?: "—"))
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
                var shown = when (selectedTab) { "HOME" -> ranked.take(3); "ANALYSIS" -> rankedAll; else -> ranked }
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
                        text = if (enabled) "Остановить авто" else "Авто — проверка APK"
                        textSize = 10f
                        buttonStyle(this, if (enabled) Color.rgb(195, 25, 48) else muted)
                        layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                        isEnabled = enabled && !serverPaperLoading
                        setOnClickListener { emergencyStopWithConfirmation() }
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
                val futuresSnapshot = bybit
                content.addView(label(
                    if (futuresSnapshot == null) "Bybit Futures: загрузка..."
                    else if (futuresSnapshot.error != null) "Bybit Futures: ошибка загрузки"
                    else "Bybit Futures: ${futuresSnapshot.eligible} кандидатов LONG • проверено пар: ${futuresSnapshot.scanned}",
                    12f, muted
                ))
                futuresSnapshot?.error?.let { content.addView(label("Ошибка Futures: $it", 11f, Color.rgb(245, 95, 95))) }
            } else {
                val result = y
                content.addView(label(
                    "Источник: ${result.source}\nПроверено пар: ${result.scanned} • Кандидатов Futures LONG: ${result.eligible}\nBTC market state: ${result.btcState}",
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
                        val connection = URL("https://api.bybit.com/v5/market/tickers?category=linear").openConnection() as HttpURLConnection
                        val json = try {
                            connection.requestMethod = "GET"
                            connection.useCaches = false
                            connection.connectTimeout = 15000
                            connection.readTimeout = 20000
                            connection.setRequestProperty("Accept", "application/json")
                            connection.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
                            connection.setRequestProperty("Pragma", "no-cache")
                            if (connection.responseCode !in 200..299) throw Exception("HTTP ${connection.responseCode}")
                            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        } finally {
                            connection.disconnect()
                        }
                        if (json.optInt("retCode", -1) != 0) throw Exception(json.optString("retMsg", "Bybit API error"))
                        val list = json.optJSONObject("result")?.optJSONArray("list") ?: JSONArray()
                        val allPairs = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                            .filter { it.optString("symbol").isNotBlank() }
                        totalPairs = allPairs.size
                        allPairs.forEach { ticker ->
                            val change = ticker.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0
                            when {
                                change > 0.0 -> risingPairs++
                                change < 0.0 -> fallingPairs++
                                else -> unchangedPairs++
                            }
                        }
                        // Live Market displays every available Bybit linear ticker, including non-USDT pairs.
                        rows = allPairs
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
                    val connection = URL(address).openConnection() as HttpURLConnection
                    val raw = try {
                        connection.requestMethod = "GET"
                        connection.connectTimeout = 20000
                        connection.readTimeout = 30000
                        connection.setRequestProperty("Accept", "application/json")
                        connection.setRequestProperty("User-Agent", "HAN-INVEST-Android/2.5")
                        if (connection.responseCode !in 200..299) throw Exception("HTTP ${connection.responseCode}")
                        connection.inputStream.bufferedReader().use { it.readText() }
                    } finally {
                        connection.disconnect()
                    }
                    val json = JSONObject(raw)
                    val futuresMode = json.has("candidates")
                    val array = if (futuresMode) json.optJSONArray("candidates") ?: JSONArray()
                        else json.optJSONArray("assets") ?: JSONArray()
                    val list = (0 until array.length()).map { index ->
                        val item = array.getJSONObject(index)
                        if (futuresMode) {
                            JSONObject()
                                .put("symbol", item.optString("symbol"))
                                .put("price", item.optDouble("last_price", 0.0))
                                .put("score", item.optInt("score", 0))
                                .put("eligible", item.optBoolean("eligible", false))
                                .put("eligibility_reason", item.optString("eligibility_reason", ""))
                                .put("signal", item.optString("signal", "WATCH"))
                                .put("turnover_24h_usdt", item.optDouble("turnover_24h_usdt", 0.0))
                                .put("funding_rate", item.optString("funding_rate", "—"))
                                .put("volume_analysis", item.optJSONObject("volume_analysis") ?: JSONObject())
                                .put("rsi_14", item.opt("rsi_14") ?: JSONObject.NULL)
                                .put("atr_14", item.opt("atr_14") ?: JSONObject.NULL)
                                .put("ema20", item.opt("ema20") ?: JSONObject.NULL)
                                .put("ma20", item.opt("ma20") ?: JSONObject.NULL)
                                .put("ma50", item.opt("ma50") ?: JSONObject.NULL)
                                .put("change_1h_pct", item.opt("change_1h_pct") ?: JSONObject.NULL)
                                .put("paper_only", true)
                        } else item
                    }
                    val btc = json.optJSONObject("btc_market_filter")
                    val source = json.optString("source", "Bybit USDT Linear Perpetual")
                    ExchangeResult(
                        exchange, source,
                        if (futuresMode) json.optInt("scanned_pairs", list.size) else json.optInt("scanned", list.size),
                        if (futuresMode) json.optInt("candidates_count", list.size) else json.optInt("eligible_pairs", 0),
                        btc?.optString("market_state", "UNKNOWN") ?: "FUTURES",
                        btc?.optBoolean("available", false) ?: true,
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
                        connection.connectTimeout = 15000
                        connection.readTimeout = 20000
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
                            val account = payload.optJSONObject("account") ?: JSONObject()
                            val positions = payload.optJSONArray("open_positions") ?: JSONArray()
                            val normalizedPositions = JSONArray()
                            var positionValue = 0.0
                            for (i in 0 until positions.length()) {
                                val position = positions.optJSONObject(i) ?: continue
                                val notional = position.optDouble("notional_usdt", 0.0)
                                positionValue += notional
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
                                val side = when (event) {
                                    "OPEN" -> "BUY"
                                    "CLOSE" -> "SELL"
                                    else -> event
                                }
                                normalizedHistory.put(JSONObject(trade.toString())
                                    .put("side", side)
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
                                .put("worker_configured", payload.optBoolean("worker_configured", false))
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

        togglePaperServer = { _ ->
            serverPaperError = "Управление Futures запускается только после настройки серверного worker."
            render()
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
                "https://han-invest-api-test.onrender.com/api/v1/futures/paper/scan?limit=500") {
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