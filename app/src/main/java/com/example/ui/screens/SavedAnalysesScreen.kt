package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CandlestickChart
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.core.FormatUtils
import com.example.core.TimeUtils
import com.example.data.model.SavedAnalysis
import com.example.ui.components.CopyablePriceCell
import com.example.ui.components.EmptyStateView
import com.example.ui.components.ErrorStateView
import com.example.ui.components.LoadingStateView
import com.example.ui.components.MetricCell
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill
import com.example.ui.components.TerminalCard
import com.example.ui.theme.BearishRed
import com.example.ui.theme.BearishRedMuted
import com.example.ui.theme.BullishGreen
import com.example.ui.theme.BullishGreenMuted
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanInfo
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.GoldAccent
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TextTertiary
import com.example.ui.theme.VioletAccent
import com.example.ui.theme.VioletContainer
import com.example.ui.viewmodel.DataUiState

@Composable
fun SavedAnalysesScreen(
    analysesState: DataUiState<List<SavedAnalysis>>,
    tzId: String,
    isGuest: Boolean,
    onInspectSymbol: (String) -> Unit,
    onDeleteAnalysis: (String) -> Unit,
    onSignInRequest: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (isGuest) {
            item {
                TerminalCard(borderColor = CyanInfo.copy(alpha = 0.45f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Local Guest Archive", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = CyanInfo)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "SMC snapshots are saved locally on this device. Sign in with Google to sync across devices.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = onSignInRequest,
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("Sign In")
                        }
                    }
                }
            }
        }
        item {
            SectionHeader(
                "Saved SMC Snapshots",
                "Archived 3-TF SMC setups and decision evaluations"
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Filter by symbol or bias (e.g. BTC, BULLISH)...") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = TextSecondary) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("saved_analyses_search")
            )
        }

        when (analysesState) {
            is DataUiState.Loading -> item { LoadingStateView("Loading saved analyses...") }
            is DataUiState.Error -> item { ErrorStateView(analysesState.message) }
            is DataUiState.Success -> {
                val query = searchQuery.trim()
                val filtered = if (query.isEmpty()) {
                    analysesState.data
                } else {
                    analysesState.data.filter {
                        it.symbol.contains(query, ignoreCase = true) ||
                            it.provider.contains(query, ignoreCase = true) ||
                            it.bias.contains(query, ignoreCase = true) ||
                            it.summary.contains(query, ignoreCase = true)
                    }
                }
                if (filtered.isEmpty()) {
                    item {
                        EmptyStateView(
                            icon = Icons.Outlined.BookmarkBorder,
                            title = if (analysesState.data.isEmpty()) "No saved analyses yet" else "No matching analyses",
                            message = if (analysesState.data.isEmpty()) {
                                "Run a 3-TF SMC analysis under the Analysis tab and tap Save Setup Snapshot."
                            } else {
                                "Try clearing your search filter."
                            }
                        )
                    }
                } else {
                    items(filtered, key = { it.id }) { item ->
                        SavedAnalysisCard(
                            analysis = item,
                            tzId = tzId,
                            onInspectSymbol = { onInspectSymbol(item.symbol) },
                            onDelete = { onDeleteAnalysis(item.id) }
                        )
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SavedAnalysisCard(
    analysis: SavedAnalysis,
    tzId: String,
    onInspectSymbol: () -> Unit,
    onDelete: () -> Unit
) {
    val isBull = analysis.bias.contains("BULL", ignoreCase = true) || analysis.bias.contains("BUY", ignoreCase = true)
    val isBear = analysis.bias.contains("BEAR", ignoreCase = true) || analysis.bias.contains("SELL", ignoreCase = true)
    val biasColor = when {
        isBull -> BullishGreen
        isBear -> BearishRed
        else -> TextSecondary
    }
    val biasBg = when {
        isBull -> BullishGreenMuted
        isBear -> BearishRedMuted
        else -> ObsidianSurfaceVariant
    }
    val isAi = !analysis.provider.equals("SMC_ENGINE", ignoreCase = true)

    TerminalCard(borderColor = biasColor.copy(alpha = 0.35f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(analysis.symbol, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                    StatusPill(
                        text = analysis.provider,
                        color = if (isAi) VioletAccent else CyanInfo,
                        backgroundColor = if (isAi) VioletContainer else CyanContainer
                    )
                    StatusPill(analysis.bias, biasColor, biasBg)
                }
                Spacer(Modifier.height(3.dp))
                val ts = analysis.createdAt?.toDate()?.time
                Text(
                    "${analysis.directionTf}→${analysis.middleTf}→${analysis.entryTf} · ${analysis.setupStatus}" +
                        (ts?.let { " · ${TimeUtils.formatDateTime(it, tzId)} ${TimeUtils.tzShortLabel(tzId)}" } ?: ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextTertiary
                )
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete saved analysis", tint = BearishRed)
            }
        }

        if (analysis.entryPrice != null && analysis.stopLoss != null && analysis.takeProfit != null) {
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CopyablePriceCell("Entry", FormatUtils.formatPrice(analysis.entryPrice, analysis.symbol), GoldAccent, Modifier.weight(1f))
                CopyablePriceCell("SL", FormatUtils.formatPrice(analysis.stopLoss, analysis.symbol), BearishRed, Modifier.weight(1f))
                CopyablePriceCell("TP", FormatUtils.formatPrice(analysis.takeProfit, analysis.symbol), BullishGreen, Modifier.weight(1f))
                analysis.riskReward?.let { rr ->
                    MetricCell("R:R", FormatUtils.formatRatio(rr), CyanInfo, Modifier.weight(0.75f))
                }
            }
        }

        if (analysis.summary.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(analysis.summary, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        }
        if (analysis.invalidation.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text("Invalidation: ${analysis.invalidation}", style = MaterialTheme.typography.labelSmall, color = BearishRed)
        }

        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onInspectSymbol,
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) {
            Icon(Icons.Outlined.CandlestickChart, contentDescription = null, tint = EmeraldPrimary)
            Spacer(Modifier.width(6.dp))
            Text("Open ${analysis.symbol} Chart")
        }
    }
}
