package com.haninvest.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.view.View
import kotlin.math.max
import kotlin.math.min

data class BybitCandle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
)

class BybitCandlestickView(context: Context) : View(context) {
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(48, 61, 91)
        strokeWidth = resources.displayMetrics.density
        style = Paint.Style.STROKE
    }
    private val upPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(28, 205, 133)
        style = Paint.Style.FILL
    }
    private val downPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(238, 75, 99)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(158, 169, 197)
        textSize = 10f * resources.displayMetrics.scaledDensity
    }
    private var candles: List<BybitCandle> = emptyList()

    fun setCandles(value: List<BybitCandle>) {
        candles = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val data = candles.takeLast(100)
        if (data.isEmpty()) return
        val d = resources.displayMetrics.density
        val left = 8f * d
        val right = width - 58f * d
        val top = 12f * d
        val bottom = height - 42f * d
        val volumeTop = height - 34f * d
        val volumeBottom = height - 8f * d
        val chartWidth = max(1f, right - left)
        val chartHeight = max(1f, bottom - top)
        val minPrice = data.minOf { it.low }
        val maxPrice = data.maxOf { it.high }
        val spread = max(maxPrice - minPrice, maxPrice * 0.000001)
        val paddedMin = minPrice - spread * 0.04
        val paddedMax = maxPrice + spread * 0.04
        val priceRange = max(paddedMax - paddedMin, 0.00000001)
        val maxVolume = max(data.maxOf { it.volume }, 0.00000001)
        for (i in 0..4) {
            val y = top + chartHeight * i / 4f
            canvas.drawLine(left, y, right, y, gridPaint)
            val price = paddedMax - (paddedMax - paddedMin) * i / 4.0
            canvas.drawText(String.format(java.util.Locale.US, "%.6g", price), right + 4f * d, y + 3f * d, textPaint)
        }
        canvas.drawLine(left, volumeTop, right, volumeTop, gridPaint)
        val step = chartWidth / data.size
        val bodyWidth = max(2f * d, step * 0.62f)
        data.forEachIndexed { index, candle ->
            val x = left + step * (index + 0.5f)
            val yHigh = bottom - ((candle.high - paddedMin) / priceRange).toFloat() * chartHeight
            val yLow = bottom - ((candle.low - paddedMin) / priceRange).toFloat() * chartHeight
            val yOpen = bottom - ((candle.open - paddedMin) / priceRange).toFloat() * chartHeight
            val yClose = bottom - ((candle.close - paddedMin) / priceRange).toFloat() * chartHeight
            val paint = if (candle.close >= candle.open) upPaint else downPaint
            canvas.drawLine(x, yHigh, x, yLow, paint)
            val bodyTop = min(yOpen, yClose)
            val bodyBottom = max(yOpen, yClose)
            canvas.drawRect(x - bodyWidth / 2f, bodyTop, x + bodyWidth / 2f, max(bodyTop + 1.5f * d, bodyBottom), paint)
            val volumeHeight = ((candle.volume / maxVolume).toFloat() * (volumeBottom - volumeTop))
            canvas.drawRect(x - bodyWidth / 2f, volumeBottom - volumeHeight, x + bodyWidth / 2f, volumeBottom, paint)
        }
        canvas.drawText("Объём", left, volumeTop - 3f * d, textPaint)
    }
}
