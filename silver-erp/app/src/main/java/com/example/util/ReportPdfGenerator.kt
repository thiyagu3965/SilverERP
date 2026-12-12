package com.example.util

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.FileProvider
import com.example.data.model.StatementCalculator
import com.example.data.model.StatementRow
import com.example.data.model.TransactionType
import com.example.ui.localization.AppStrings
import com.example.ui.localization.EnglishStrings
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ReportPdfGenerator {

    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842
    private const val MARGIN_X = 28f

    fun generateStatementPdf(
        context: Context,
        shopName: String,
        rows: List<StatementRow>,
        totalDelivery: Double,
        totalReturn: Double,
        currentHold: Double,
        strings: AppStrings = EnglishStrings,
        isAllShops: Boolean = shopName == strings.allShops
    ): Uri {
        val pdfDocument = PdfDocument()

        try {
            val headerBgPaint = Paint().apply {
                color = Color.parseColor("#16216A")
                style = Paint.Style.FILL
            }
            val summaryBgPaint = Paint().apply {
                color = Color.parseColor("#F1F5F9")
                style = Paint.Style.FILL
            }
            val altRowBgPaint = Paint().apply {
                color = Color.parseColor("#F8FAFC")
                style = Paint.Style.FILL
            }
            val linePaint = Paint().apply {
                color = Color.parseColor("#CBD5E1")
                strokeWidth = 0.8f
            }
            val headerLinePaint = Paint().apply {
                color = Color.parseColor("#64748B")
                strokeWidth = 1.2f
            }

            val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 18f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#E2E8F0")
                textSize = 11f
            }
            val summaryLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1E293B")
                textSize = 10.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val holdSummaryPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#EA580C")
                textSize = 11f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.RIGHT
            }
            val colHeaderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#0F172A")
                textSize = 9.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val cellPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1E293B")
                textSize = 9f
            }
            val deliveryTypePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1D4ED8")
                textSize = 9f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val returnTypePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#047857")
                textSize = 9f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val balancePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#0F172A")
                textSize = 9f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val negativeBalancePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#DC2626")
                textSize = 9f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val shopSubPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#64748B")
                textSize = 7.5f
            }
            val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#64748B")
                textSize = 8.5f
            }

            // Column X positions (within 28..567)
            val colDateX = MARGIN_X + 4f
            val colTypeX = MARGIN_X + 78f
            val colWeightRightX = MARGIN_X + 245f
            val colTouchRightX = MARGIN_X + 340f
            val colPureRightX = MARGIN_X + 435f
            val colBalanceRightX = PAGE_WIDTH - MARGIN_X - 4f

            val showShopInRows = isAllShops
            val rowHeight = if (showShopInRows) 32f else 24f
            val maxContentY = PAGE_HEIGHT - 44f
            val generatedOn = SimpleDateFormat("yyyy-MM-dd hh:mm a", Locale.getDefault()).format(Date())

            fun drawBannerAndSummary(canvas: Canvas): Float {
                canvas.drawRect(0f, 0f, PAGE_WIDTH.toFloat(), 74f, headerBgPaint)
                canvas.drawText("KKY SILVERS - Salem", MARGIN_X, 32f, titlePaint)
                drawTextMultiline(canvas, "${strings.pdfShopPrefix} $shopName", subtitlePaint, MARGIN_X, 44f, PAGE_WIDTH - (2 * MARGIN_X))

                val summaryRect = RectF(MARGIN_X, 88f, PAGE_WIDTH - MARGIN_X, 122f)
                canvas.drawRoundRect(summaryRect, 8f, 8f, summaryBgPaint)

                canvas.drawText("${strings.pdfDeliverySummary}: ${totalDelivery}g", MARGIN_X + 12f, 109f, summaryLabelPaint)
                canvas.drawText("${strings.pdfReturnSummary}: ${totalReturn}g", MARGIN_X + 165f, 109f, summaryLabelPaint)
                canvas.drawText("${strings.pdfHoldSummary}: ${currentHold}g", PAGE_WIDTH - MARGIN_X - 12f, 109f, holdSummaryPaint)

                return 142f
            }

            fun drawTableHeader(canvas: Canvas, y: Float): Float {
                canvas.drawText(strings.colDate, colDateX, y, colHeaderPaint)
                canvas.drawText(strings.colType, colTypeX, y, colHeaderPaint)

                colHeaderPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(strings.colWeight, colWeightRightX, y, colHeaderPaint)
                canvas.drawText(strings.colTouch, colTouchRightX, y, colHeaderPaint)
                canvas.drawText(strings.colPure, colPureRightX, y, colHeaderPaint)
                canvas.drawText(strings.colBalanceFull, colBalanceRightX, y, colHeaderPaint)
                colHeaderPaint.textAlign = Paint.Align.LEFT

                val lineY = y + 6f
                canvas.drawLine(MARGIN_X, lineY, PAGE_WIDTH - MARGIN_X, lineY, headerLinePaint)
                return lineY + 14f
            }

            fun drawFooter(canvas: Canvas, pageNum: Int, totalPages: Int) {
                footerPaint.textAlign = Paint.Align.LEFT
                canvas.drawText("${strings.pdfGeneratedPrefix} $generatedOn", MARGIN_X, PAGE_HEIGHT - 18f, footerPaint)
                footerPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(strings.pdfPageOf(pageNum, totalPages), PAGE_WIDTH - MARGIN_X, PAGE_HEIGHT - 18f, footerPaint)
                footerPaint.textAlign = Paint.Align.LEFT
            }

            // Pre-split rows into pages so finishPage() is always called before next startPage()
            val page1StartY = 162f
            val nextPageStartY = 60f
            val page1Cap = ((maxContentY - page1StartY) / rowHeight).toInt().coerceAtLeast(1)
            val nextPageCap = ((maxContentY - nextPageStartY) / rowHeight).toInt().coerceAtLeast(1)

            val pagedRows = mutableListOf<List<StatementRow>>()
            if (rows.isEmpty()) {
                pagedRows.add(emptyList())
            } else {
                var offset = 0
                val firstSlice = rows.subList(0, minOf(page1Cap, rows.size))
                pagedRows.add(firstSlice)
                offset += firstSlice.size
                while (offset < rows.size) {
                    val end = minOf(offset + nextPageCap, rows.size)
                    pagedRows.add(rows.subList(offset, end))
                    offset = end
                }
            }

            val totalPages = pagedRows.size
            pagedRows.forEachIndexed { pageIndex, pageRows ->
                val pageNumber = pageIndex + 1
                val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas = page.canvas

                var currentY = if (pageNumber == 1) {
                    val afterBanner = drawBannerAndSummary(canvas)
                    drawTableHeader(canvas, afterBanner)
                } else {
                    drawTableHeader(canvas, 40f)
                }

                if (pageRows.isEmpty()) {
                    canvas.drawText(strings.noReportData, colDateX, currentY + 10f, cellPaint)
                } else {
                    pageRows.forEachIndexed { rowIdx, row ->
                        val tx = row.transaction
                        val rowTop = currentY - 11f
                        if (rowIdx % 2 == 1) {
                            canvas.drawRect(MARGIN_X, rowTop, PAGE_WIDTH - MARGIN_X, rowTop + rowHeight, altRowBgPaint)
                        }

                        canvas.drawText(tx.date, colDateX, currentY, cellPaint)

                        val typeEnum = TransactionType.fromLabel(tx.type)
                        val typePaint = if (typeEnum.isDeliveryType) deliveryTypePaint else returnTypePaint
                        canvas.drawText(strings.transactionTypeDisplay(tx.type), colTypeX, currentY, typePaint)

                        cellPaint.textAlign = Paint.Align.RIGHT
                        canvas.drawText("${tx.weight}", colWeightRightX, currentY, cellPaint)
                        canvas.drawText(
                            StatementCalculator.formatTouch(tx.touch, tx.touchAdjustment),
                            colTouchRightX,
                            currentY,
                            cellPaint
                        )
                        canvas.drawText("${tx.pureWeight}", colPureRightX, currentY, cellPaint)
                        cellPaint.textAlign = Paint.Align.LEFT

                        val activeBalancePaint = if (row.runningBalance < 0) negativeBalancePaint else balancePaint
                        activeBalancePaint.textAlign = Paint.Align.RIGHT
                        canvas.drawText("${row.runningBalance}", colBalanceRightX, currentY, activeBalancePaint)
                        activeBalancePaint.textAlign = Paint.Align.LEFT

                        if (showShopInRows && tx.shopName.isNotBlank()) {
                            drawTextMultiline(canvas, tx.shopName, shopSubPaint, colTypeX, currentY + 3f, 220f)
                        }

                        val rowBottom = rowTop + rowHeight
                        canvas.drawLine(MARGIN_X, rowBottom, PAGE_WIDTH - MARGIN_X, rowBottom, linePaint)
                        currentY += rowHeight
                    }
                }

                drawFooter(canvas, pageNumber, totalPages)
                pdfDocument.finishPage(page)
            }

            val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
            val safeShop = shopName.replace(Regex("[^a-zA-Z0-9\\u0B80-\\u0BFF]+"), "_").trim('_').ifBlank { "All_Shops" }
            val fileTimestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val outFile = File(reportsDir, "Silver_Statement_${safeShop}_$fileTimestamp.pdf")

            FileOutputStream(outFile).use { fos ->
                pdfDocument.writeTo(fos)
            }

            return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        } finally {
            pdfDocument.close()
        }
    }

    private fun drawTextMultiline(
        canvas: Canvas,
        text: String,
        paint: TextPaint,
        x: Float,
        y: Float,
        maxWidth: Float
    ) {
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, maxWidth.toInt().coerceAtLeast(10))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(1)
            .build()
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }
}
