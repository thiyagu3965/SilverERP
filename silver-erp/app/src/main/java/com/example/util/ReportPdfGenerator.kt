package com.example.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.FileProvider
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Precision
import coil.size.Scale
import com.example.data.model.StatementCalculator
import com.example.data.model.StatementRow
import com.example.data.model.TransactionType
import com.example.ui.localization.AppStrings
import com.example.ui.localization.EnglishStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ReportPdfGenerator {

    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842
    private const val MARGIN_X = 24f

    // PDF column X coordinates within 24..571 (width = 547pt) including Photo column
    private const val COL_DATE_X = MARGIN_X + 2f          // 26
    private const val COL_TYPE_X = MARGIN_X + 58f         // 82
    private const val COL_WEIGHT_RIGHT_X = MARGIN_X + 168f // 192
    private const val COL_TOUCH_RIGHT_X = MARGIN_X + 232f  // 256
    private const val COL_PURE_RIGHT_X = MARGIN_X + 284f   // 308
    private const val COL_BAL_RIGHT_X = MARGIN_X + 348f    // 372
    private const val COL_PHOTO_X = MARGIN_X + 360f        // 384..571 (187pt)

    // Image-only statement columns (no Photo column) across full 547pt width
    private const val IMG_COL_DATE_X = MARGIN_X + 2f          // 26
    private const val IMG_COL_TYPE_X = MARGIN_X + 88f         // 112
    private const val IMG_COL_WEIGHT_RIGHT_X = MARGIN_X + 241f // 265
    private const val IMG_COL_TOUCH_RIGHT_X = MARGIN_X + 331f  // 355
    private const val IMG_COL_PURE_RIGHT_X = MARGIN_X + 431f   // 455
    private const val IMG_COL_BAL_RIGHT_X = PAGE_WIDTH - MARGIN_X - 2f // 569

    private const val MAX_THUMBS_PER_ROW = 3
    private const val THUMB_MAX_HEIGHT = 64f
    private const val THUMB_GAP = 5f
    private const val ROW_HEIGHT_WITH_IMAGES = 76f
    private const val ROW_HEIGHT_WITH_SHOP = 34f
    private const val ROW_HEIGHT_DEFAULT = 26f
    private const val PDF_IMAGE_MAX_DIM = 2048

    suspend fun generateStatementPdf(
        context: Context,
        shopName: String,
        rows: List<StatementRow>,
        totalDelivery: Double,
        totalReturn: Double,
        currentHold: Double,
        strings: AppStrings = EnglishStrings,
        isAllShops: Boolean = shopName == strings.allShops
    ): Uri = withContext(Dispatchers.IO) {
        val pdfDocument = PdfDocument()

        try {
            val paints = createPaints()
            val showShopInRows = isAllShops
            val rowHeights = computeRowHeights(rows, showShopInRows)
            val maxContentY = PAGE_HEIGHT - 40f
            val generatedOn = SimpleDateFormat("yyyy-MM-dd hh:mm a", Locale.getDefault()).format(Date())

            val pages = paginateRows(
                rowCount = rows.size,
                rowHeights = rowHeights,
                page1StartY = 164f,
                nextPageStartY = 62f,
                maxContentY = maxContentY
            )

            val totalPages = pages.size
            pages.forEachIndexed { pageIndex, indexRange ->
                // Load high-resolution images per page so zooming the PDF stays crisp without risking OOM
                val pageBitmaps = loadRowBitmaps(
                    context = context,
                    rows = rows,
                    indices = indexRange,
                    maxDimension = PDF_IMAGE_MAX_DIM
                )
                val pageNumber = pageIndex + 1
                val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas = page.canvas

                var currentY = if (pageNumber == 1) {
                    val afterBanner = drawBannerAndSummary(
                        canvas = canvas,
                        paints = paints,
                        shopName = shopName,
                        totalDelivery = totalDelivery,
                        totalReturn = totalReturn,
                        currentHold = currentHold,
                        strings = strings
                    )
                    drawTableHeader(canvas, paints, afterBanner, strings)
                } else {
                    drawTableHeader(canvas, paints, 40f, strings)
                }

                if (indexRange.isEmpty()) {
                    canvas.drawText(strings.noReportData, COL_DATE_X, currentY + 12f, paints.cell)
                } else {
                    indexRange.forEachIndexed { localIdx, rowIdx ->
                        val rowHeight = rowHeights[rowIdx]
                        drawStatementRow(
                            canvas = canvas,
                            paints = paints,
                            row = rows[rowIdx],
                            bitmaps = pageBitmaps[rowIdx].orEmpty(),
                            rowTop = currentY,
                            rowHeight = rowHeight,
                            isAlternate = localIdx % 2 == 1,
                            showShopName = showShopInRows,
                            strings = strings
                        )
                        currentY += rowHeight
                    }
                }

                drawFooter(canvas, paints, generatedOn, pageNumber, totalPages, PAGE_HEIGHT.toFloat(), strings)
                pdfDocument.finishPage(page)
            }

            val outFile = createOutputFile(context, shopName, "pdf")
            FileOutputStream(outFile).use { fos ->
                pdfDocument.writeTo(fos)
            }

            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        } finally {
            pdfDocument.close()
        }
    }

    suspend fun generateStatementImage(
        context: Context,
        shopName: String,
        rows: List<StatementRow>,
        totalDelivery: Double,
        totalReturn: Double,
        currentHold: Double,
        strings: AppStrings = EnglishStrings,
        isAllShops: Boolean = shopName == strings.allShops
    ): Uri = withContext(Dispatchers.IO) {
        val paints = createPaints()
        val showShopInRows = isAllShops
        val rowHeights = computeRowHeights(rows, showShopInRows, includeImages = false)
        val generatedOn = SimpleDateFormat("yyyy-MM-dd hh:mm a", Locale.getDefault()).format(Date())

        val tableStartY = 164f
        val bodyHeight = if (rows.isEmpty()) 44f else rowHeights.sum()
        val logicalHeight = (tableStartY + bodyHeight + 36f).coerceAtLeast(360f)

        // Cap bitmap height at ~10,000px to avoid OOM on very large ledgers while staying 2x sharp normally
        val scale = if (logicalHeight * 2f > 10000f) {
            (10000f / logicalHeight).coerceAtLeast(1f)
        } else {
            2f
        }

        val bitmapWidth = (PAGE_WIDTH * scale).toInt()
        val bitmapHeight = (logicalHeight * scale).toInt()
        val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)

        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.scale(scale, scale)

            val afterBanner = drawBannerAndSummary(
                canvas = canvas,
                paints = paints,
                shopName = shopName,
                totalDelivery = totalDelivery,
                totalReturn = totalReturn,
                currentHold = currentHold,
                strings = strings
            )
            var currentY = drawTableHeader(canvas, paints, afterBanner, strings, includePhotoColumn = false)

            if (rows.isEmpty()) {
                canvas.drawText(strings.noReportData, IMG_COL_DATE_X, currentY + 14f, paints.cell)
            } else {
                rows.forEachIndexed { idx, row ->
                    val rowHeight = rowHeights[idx]
                    drawStatementRow(
                        canvas = canvas,
                        paints = paints,
                        row = row,
                        bitmaps = emptyList(),
                        rowTop = currentY,
                        rowHeight = rowHeight,
                        isAlternate = idx % 2 == 1,
                        showShopName = showShopInRows,
                        strings = strings,
                        includePhotoColumn = false
                    )
                    currentY += rowHeight
                }
            }

            drawFooter(canvas, paints, generatedOn, 1, 1, logicalHeight, strings)

            val outFile = createOutputFile(context, shopName, "png")
            FileOutputStream(outFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }

            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        } finally {
            bitmap.recycle()
        }
    }

    internal fun computeRowHeights(
        rows: List<StatementRow>,
        showShopInRows: Boolean,
        includeImages: Boolean = true
    ): List<Float> {
        return rows.map { row ->
            val hasImages = includeImages && ImageUtils.parseImageUris(row.transaction.imageUri).isNotEmpty()
            val hasShopSub = showShopInRows && row.transaction.shopName.isNotBlank()
            when {
                hasImages -> ROW_HEIGHT_WITH_IMAGES
                hasShopSub -> ROW_HEIGHT_WITH_SHOP
                else -> ROW_HEIGHT_DEFAULT
            }
        }
    }

    internal fun paginateRows(
        rowCount: Int,
        rowHeights: List<Float>,
        page1StartY: Float,
        nextPageStartY: Float,
        maxContentY: Float
    ): List<List<Int>> {
        if (rowCount == 0) return listOf(emptyList())

        val pages = mutableListOf<List<Int>>()
        var currentList = mutableListOf<Int>()
        var currentY = page1StartY

        for (idx in 0 until rowCount) {
            val h = rowHeights[idx]
            if (currentList.isNotEmpty() && currentY + h > maxContentY) {
                pages.add(currentList)
                currentList = mutableListOf()
                currentY = nextPageStartY
            }
            currentList.add(idx)
            currentY += h
        }
        if (currentList.isNotEmpty()) {
            pages.add(currentList)
        }
        return pages
    }

    private suspend fun loadRowBitmaps(
        context: Context,
        rows: List<StatementRow>,
        indices: List<Int>,
        maxDimension: Int
    ): Map<Int, List<Bitmap>> = coroutineScope {
        val loader = context.imageLoader
        val jobs = indices.mapNotNull { idx ->
            val row = rows[idx]
            val uris = ImageUtils.parseImageUris(row.transaction.imageUri).take(MAX_THUMBS_PER_ROW)
            if (uris.isEmpty()) return@mapNotNull null

            async(Dispatchers.IO) {
                val bitmaps = uris.mapNotNull { uriStr ->
                    try {
                        val dataModel: Any = if (uriStr.startsWith("data:image/")) {
                            val base64Data = uriStr.substringAfter("base64,")
                            android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                        } else {
                            uriStr
                        }
                        val request = ImageRequest.Builder(context)
                            .data(dataModel)
                            .allowHardware(false)
                            .memoryCachePolicy(CachePolicy.DISABLED)
                            .size(maxDimension, maxDimension)
                            .scale(Scale.FIT)
                            .precision(Precision.INEXACT)
                            .build()
                        val result = loader.execute(request)
                        (result as? SuccessResult)?.drawable?.let { drawable ->
                            (drawable as? BitmapDrawable)?.bitmap
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
                idx to bitmaps
            }
        }
        jobs.awaitAll().toMap()
    }

    private fun createOutputFile(context: Context, shopName: String, extension: String): File {
        val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
        val safeShop = shopName.replace(Regex("[^a-zA-Z0-9\\u0B80-\\u0BFF]+"), "_").trim('_').ifBlank { "All_Shops" }
        val fileTimestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        return File(reportsDir, "Silver_Statement_${safeShop}_$fileTimestamp.$extension")
    }

    private fun drawBannerAndSummary(
        canvas: Canvas,
        paints: ReportPaints,
        shopName: String,
        totalDelivery: Double,
        totalReturn: Double,
        currentHold: Double,
        strings: AppStrings
    ): Float {
        canvas.drawRect(0f, 0f, PAGE_WIDTH.toFloat(), 74f, paints.headerBg)
        canvas.drawText("KKY SILVERS - Salem", MARGIN_X, 32f, paints.title)
        drawTextMultiline(canvas, "${strings.pdfShopPrefix} $shopName", paints.subtitle, MARGIN_X, 44f, PAGE_WIDTH - (2 * MARGIN_X))

        val summaryRect = RectF(MARGIN_X, 88f, PAGE_WIDTH - MARGIN_X, 122f)
        canvas.drawRoundRect(summaryRect, 8f, 8f, paints.summaryBg)

        canvas.drawText("${strings.pdfDeliverySummary}: ${totalDelivery}g", MARGIN_X + 12f, 109f, paints.summaryLabel)
        canvas.drawText("${strings.pdfReturnSummary}: ${totalReturn}g", MARGIN_X + 175f, 109f, paints.summaryLabel)
        canvas.drawText("${strings.pdfHoldSummary}: ${currentHold}g", PAGE_WIDTH - MARGIN_X - 12f, 109f, paints.holdSummary)

        return 142f
    }

    private fun drawTableHeader(
        canvas: Canvas,
        paints: ReportPaints,
        y: Float,
        strings: AppStrings,
        includePhotoColumn: Boolean = true
    ): Float {
        val dateX = if (includePhotoColumn) COL_DATE_X else IMG_COL_DATE_X
        val typeX = if (includePhotoColumn) COL_TYPE_X else IMG_COL_TYPE_X
        val weightX = if (includePhotoColumn) COL_WEIGHT_RIGHT_X else IMG_COL_WEIGHT_RIGHT_X
        val touchX = if (includePhotoColumn) COL_TOUCH_RIGHT_X else IMG_COL_TOUCH_RIGHT_X
        val pureX = if (includePhotoColumn) COL_PURE_RIGHT_X else IMG_COL_PURE_RIGHT_X
        val balX = if (includePhotoColumn) COL_BAL_RIGHT_X else IMG_COL_BAL_RIGHT_X

        canvas.drawText(strings.colDate, dateX, y, paints.colHeader)
        canvas.drawText(strings.colType, typeX, y, paints.colHeader)

        paints.colHeader.textAlign = Paint.Align.RIGHT
        canvas.drawText(strings.colWeight, weightX, y, paints.colHeader)
        canvas.drawText(strings.colTouch, touchX, y, paints.colHeader)
        canvas.drawText(strings.colPure, pureX, y, paints.colHeader)
        canvas.drawText(strings.colBalanceFull, balX, y, paints.colHeader)
        paints.colHeader.textAlign = Paint.Align.LEFT

        if (includePhotoColumn) {
            canvas.drawText(strings.colPhoto, COL_PHOTO_X, y, paints.colHeader)
        }

        val lineY = y + 6f
        canvas.drawLine(MARGIN_X, lineY, PAGE_WIDTH - MARGIN_X, lineY, paints.headerLine)
        return lineY + 2f
    }

    private fun drawStatementRow(
        canvas: Canvas,
        paints: ReportPaints,
        row: StatementRow,
        bitmaps: List<Bitmap>,
        rowTop: Float,
        rowHeight: Float,
        isAlternate: Boolean,
        showShopName: Boolean,
        strings: AppStrings,
        includePhotoColumn: Boolean = true
    ) {
        val tx = row.transaction
        val rowBottom = rowTop + rowHeight
        if (isAlternate) {
            canvas.drawRect(MARGIN_X, rowTop, PAGE_WIDTH - MARGIN_X, rowBottom, paints.altRowBg)
        }

        val hasShopSub = showShopName && tx.shopName.isNotBlank()
        val textY = when {
            includePhotoColumn && rowHeight >= ROW_HEIGHT_WITH_IMAGES && hasShopSub -> rowTop + 34f
            includePhotoColumn && rowHeight >= ROW_HEIGHT_WITH_IMAGES -> rowTop + 41f
            hasShopSub -> rowTop + 14f
            else -> rowTop + 16f
        }

        val dateX = if (includePhotoColumn) COL_DATE_X else IMG_COL_DATE_X
        val typeX = if (includePhotoColumn) COL_TYPE_X else IMG_COL_TYPE_X
        val weightX = if (includePhotoColumn) COL_WEIGHT_RIGHT_X else IMG_COL_WEIGHT_RIGHT_X
        val touchX = if (includePhotoColumn) COL_TOUCH_RIGHT_X else IMG_COL_TOUCH_RIGHT_X
        val pureX = if (includePhotoColumn) COL_PURE_RIGHT_X else IMG_COL_PURE_RIGHT_X
        val balX = if (includePhotoColumn) COL_BAL_RIGHT_X else IMG_COL_BAL_RIGHT_X

        canvas.drawText(tx.date, dateX, textY, paints.cell)

        val typeEnum = TransactionType.fromLabel(tx.type)
        val typePaint = if (typeEnum.isDeliveryType) paints.deliveryType else paints.returnType
        val displayType = strings.transactionTypeDisplay(tx.type)
        drawTextMultiline(canvas, displayType, typePaint, typeX, textY - 9f, if (includePhotoColumn) 68f else 90f)

        paints.cell.textAlign = Paint.Align.RIGHT
        canvas.drawText("${tx.weight}", weightX, textY, paints.cell)
        canvas.drawText(
            StatementCalculator.formatTouch(tx.touch, tx.touchAdjustment),
            touchX,
            textY,
            paints.cell
        )
        canvas.drawText("${tx.pureWeight}", pureX, textY, paints.cell)
        paints.cell.textAlign = Paint.Align.LEFT

        val activeBalancePaint = if (row.runningBalance < 0) paints.negativeBalance else paints.balance
        activeBalancePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("${row.runningBalance}", balX, textY, activeBalancePaint)
        activeBalancePaint.textAlign = Paint.Align.LEFT

        if (hasShopSub) {
            drawTextMultiline(canvas, tx.shopName, paints.shopSub, typeX, textY + 4f, if (includePhotoColumn) 145f else 200f)
        }

        if (includePhotoColumn) {
            if (bitmaps.isNotEmpty()) {
                val count = bitmaps.size.coerceAtMost(MAX_THUMBS_PER_ROW)
                val maxSlotWidth = when (count) {
                    1 -> 110f
                    2 -> 76f
                    else -> 58f
                }
                var cursorX = COL_PHOTO_X
                bitmaps.take(MAX_THUMBS_PER_ROW).forEach { bmp ->
                    val drawnWidth = drawFittedBitmap(
                        canvas = canvas,
                        bitmap = bmp,
                        left = cursorX,
                        rowTop = rowTop,
                        rowHeight = rowHeight,
                        maxWidth = maxSlotWidth,
                        bitmapPaint = paints.bitmap,
                        borderPaint = paints.thumbBorder
                    )
                    cursorX += drawnWidth + THUMB_GAP
                }
            } else {
                canvas.drawText("-", COL_PHOTO_X + 12f, textY, paints.shopSub)
            }
        }

        canvas.drawLine(MARGIN_X, rowBottom, PAGE_WIDTH - MARGIN_X, rowBottom, paints.line)
    }

    private fun drawFittedBitmap(
        canvas: Canvas,
        bitmap: Bitmap,
        left: Float,
        rowTop: Float,
        rowHeight: Float,
        maxWidth: Float,
        bitmapPaint: Paint,
        borderPaint: Paint
    ): Float {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return 0f

        val scale = minOf(maxWidth / bitmap.width.toFloat(), THUMB_MAX_HEIGHT / bitmap.height.toFloat())
        val destWidth = (bitmap.width * scale).coerceAtLeast(1f)
        val destHeight = (bitmap.height * scale).coerceAtLeast(1f)
        val top = rowTop + (rowHeight - destHeight) / 2f
        val dest = RectF(left, top, left + destWidth, top + destHeight)

        // Draw full uncropped source bitmap so zooming the PDF retains maximum detail
        canvas.drawBitmap(bitmap, null, dest, bitmapPaint)
        canvas.drawRect(dest, borderPaint)
        return destWidth
    }

    private fun drawFooter(
        canvas: Canvas,
        paints: ReportPaints,
        generatedOn: String,
        pageNum: Int,
        totalPages: Int,
        pageHeight: Float,
        strings: AppStrings
    ) {
        paints.footer.textAlign = Paint.Align.LEFT
        canvas.drawText("${strings.pdfGeneratedPrefix} $generatedOn", MARGIN_X, pageHeight - 16f, paints.footer)
        paints.footer.textAlign = Paint.Align.RIGHT
        canvas.drawText(strings.pdfPageOf(pageNum, totalPages), PAGE_WIDTH - MARGIN_X, pageHeight - 16f, paints.footer)
        paints.footer.textAlign = Paint.Align.LEFT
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

    private class ReportPaints(
        val headerBg: Paint,
        val summaryBg: Paint,
        val altRowBg: Paint,
        val line: Paint,
        val headerLine: Paint,
        val thumbBorder: Paint,
        val bitmap: Paint,
        val title: TextPaint,
        val subtitle: TextPaint,
        val summaryLabel: TextPaint,
        val holdSummary: TextPaint,
        val colHeader: TextPaint,
        val cell: TextPaint,
        val deliveryType: TextPaint,
        val returnType: TextPaint,
        val balance: TextPaint,
        val negativeBalance: TextPaint,
        val shopSub: TextPaint,
        val footer: TextPaint
    )

    private fun createPaints(): ReportPaints {
        return ReportPaints(
            headerBg = Paint().apply {
                color = Color.parseColor("#16216A")
                style = Paint.Style.FILL
            },
            summaryBg = Paint().apply {
                color = Color.parseColor("#F1F5F9")
                style = Paint.Style.FILL
            },
            altRowBg = Paint().apply {
                color = Color.parseColor("#F8FAFC")
                style = Paint.Style.FILL
            },
            line = Paint().apply {
                color = Color.parseColor("#CBD5E1")
                strokeWidth = 0.8f
            },
            headerLine = Paint().apply {
                color = Color.parseColor("#64748B")
                strokeWidth = 1.2f
            },
            thumbBorder = Paint().apply {
                color = Color.parseColor("#94A3B8")
                style = Paint.Style.STROKE
                strokeWidth = 0.8f
            },
            bitmap = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                isFilterBitmap = true
                isDither = true
            },
            title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 18f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            },
            subtitle = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#E2E8F0")
                textSize = 11f
            },
            summaryLabel = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1E293B")
                textSize = 10.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            },
            holdSummary = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#EA580C")
                textSize = 11f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.RIGHT
            },
            colHeader = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#0F172A")
                textSize = 9f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            },
            cell = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1E293B")
                textSize = 8.5f
            },
            deliveryType = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1D4ED8")
                textSize = 8.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            },
            returnType = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#047857")
                textSize = 8.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            },
            balance = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#0F172A")
                textSize = 8.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            },
            negativeBalance = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#DC2626")
                textSize = 8.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            },
            shopSub = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#64748B")
                textSize = 7.5f
            },
            footer = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#64748B")
                textSize = 8.5f
            }
        )
    }
}
