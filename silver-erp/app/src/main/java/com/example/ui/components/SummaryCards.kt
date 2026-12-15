package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallMade
import androidx.compose.material.icons.filled.CallReceived
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Store
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.HoldSummary
import com.example.ui.localization.LocalAppStrings
import com.example.ui.theme.adaptiveDeliveryColor
import com.example.ui.theme.adaptiveHoldColor
import com.example.ui.theme.adaptivePurpleColor
import com.example.ui.theme.adaptiveReturnColor
import com.example.ui.theme.isAppDarkTheme

@Composable
fun SummaryCardsSection(
    summary: HoldSummary,
    modifier: Modifier = Modifier,
    onShopClick: () -> Unit = {},
    onDeliveryClick: () -> Unit = {},
    onReturnClick: () -> Unit = {}
) {
    val strings = LocalAppStrings.current
    val isDark = isAppDarkTheme()
    val deliveryColor = adaptiveDeliveryColor()
    val returnColor = adaptiveReturnColor()
    val holdColor = adaptiveHoldColor()
    val purpleColor = adaptivePurpleColor()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SummaryCard(
                title = strings.totalDelivery,
                value = "${summary.totalDelivery} g",
                subtitle = strings.pureSilverIssued,
                icon = Icons.Default.CallMade,
                containerColor = if (isDark) Color(0xFF172554) else Color(0xFFEFF6FF),
                contentColor = deliveryColor,
                isDark = isDark,
                modifier = Modifier.weight(1f),
                onClick = onDeliveryClick
            )

            SummaryCard(
                title = strings.totalReturn,
                value = "${summary.totalReturn} g",
                subtitle = strings.kachaAndFine,
                icon = Icons.Default.CallReceived,
                containerColor = if (isDark) Color(0xFF064E3B) else Color(0xFFECFDF5),
                contentColor = returnColor,
                isDark = isDark,
                modifier = Modifier.weight(1f),
                onClick = onReturnClick
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SummaryCard(
                title = strings.currentHold,
                value = "${summary.currentHold} g",
                subtitle = strings.deliveryMinusReturn,
                icon = Icons.Default.Lock,
                containerColor = if (isDark) Color(0xFF451A03) else Color(0xFFFFFBEB),
                contentColor = holdColor,
                isDark = isDark,
                modifier = Modifier.weight(1f)
            )

            SummaryCard(
                title = strings.totalShops,
                value = "${summary.totalShops}",
                subtitle = strings.activePartners,
                icon = Icons.Default.Store,
                containerColor = if (isDark) Color(0xFF2E1065) else Color(0xFFF3E8FF),
                contentColor = purpleColor,
                isDark = isDark,
                modifier = Modifier.weight(1f),
                onClick = onShopClick
            )
        }
    }
}

@Composable
fun SummaryCard(
    title: String,
    value: String,
    subtitle: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    isDark: Boolean = isAppDarkTheme(),
    onClick: () -> Unit = {}
) {
    val titleColor = if (isDark) Color(0xFFCBD5E1) else Color(0xFF475569)
    val valueColor = if (isDark) Color(0xFFF8FAFC) else Color(0xFF0F172A)
    val subtitleColor = if (isDark) Color(0xFF94A3B8) else Color(0xFF64748B)

    Card(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = if (isDark) BorderStroke(1.dp, contentColor.copy(alpha = 0.28f)) else null,
        elevation = CardDefaults.cardElevation(defaultElevation = if (isDark) 0.dp else 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = titleColor,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 6.dp)
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(contentColor.copy(alpha = if (isDark) 0.22f else 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = contentColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = valueColor,
                fontSize = 19.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(3.dp))

            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = subtitleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
