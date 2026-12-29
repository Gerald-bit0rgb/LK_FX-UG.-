package com.example.ui.components

import android.graphics.Color as AndroidColor
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.example.data.local.ChartOverlaySettings
import com.example.data.model.AiAnnotationType
import com.example.data.model.AiChartAnnotation
import com.example.data.model.Candle
import com.example.data.model.MarketBias
import com.example.data.model.SavedDrawing
import org.json.JSONArray
import org.json.JSONObject

/**
 * TradingView Lightweight Charts renderer. Market candles remain sourced by the existing
 * OANDA/Deriv providers; this view only renders the supplied app data and AI annotations.
 */
@Composable
fun TradingViewLightweightChart(
    symbol: String,
    timeframeCode: String,
    candles: List<Candle>,
    annotations: List<AiChartAnnotation>,
    overlays: ChartOverlaySettings,
    savedDrawings: List<SavedDrawing>,
    bidPrice: Double?,
    modifier: Modifier = Modifier
) {
    val payload = remember(symbol, timeframeCode, candles, annotations, overlays, savedDrawings, bidPrice) {
        buildPayload(symbol, timeframeCode, candles, filterAiAnnotations(annotations, overlays), savedDrawings, bidPrice)
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                setBackgroundColor(AndroidColor.rgb(11, 17, 32))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        super.onPageFinished(view, url)
                        val latest = view.tag as? String ?: "{}"
                        view.evaluateJavascript("window.renderMarketData && window.renderMarketData($latest);", null)
                    }
                }
                tag = payload
                loadDataWithBaseURL(
                    "https://appassets.androidplatform.net/",
                    CHART_HTML,
                    "text/html",
                    "UTF-8",
                    null
                )
            }
        },
        update = { webView ->
            webView.tag = payload
            webView.evaluateJavascript("window.renderMarketData && window.renderMarketData($payload);", null)
        }
    )
}

private fun buildPayload(
    symbol: String,
    timeframeCode: String,
    candles: List<Candle>,
    annotations: List<AiChartAnnotation>,
    savedDrawings: List<SavedDrawing>,
    bidPrice: Double?
): String {
    val ordered = candles.asSequence()
        .filter { it.openTimeMs > 0L && it.open.isFinite() && it.high.isFinite() && it.low.isFinite() && it.close.isFinite() }
        .sortedBy { it.openTimeMs }
        .distinctBy { it.openTimeMs }
        .toList()

    val bars = JSONArray()
    ordered.forEach { candle ->
        bars.put(JSONObject()
            .put("time", candle.openTimeMs / 1000L)
            .put("open", candle.open)
            .put("high", candle.high)
            .put("low", candle.low)
            .put("close", candle.close))
    }

    val markers = JSONArray()
    val priceLines = JSONArray()
    annotations.forEach { annotation ->
        val color = if (annotation.direction == MarketBias.BULLISH) "#22c55e" else "#ef5350"
        val anchor = ordered.minByOrNull { kotlin.math.abs(it.openTimeMs - annotation.startTimestampMs) }
        val isZone = annotation.annotationType.isZone

        if (!isZone && anchor != null && annotation.price != null && annotation.price.isFinite()) {
            val isHigh = annotation.annotationType in setOf(
                AiAnnotationType.SWING_HIGH, AiAnnotationType.HH, AiAnnotationType.LH,
                AiAnnotationType.BSL, AiAnnotationType.EQH
            )
            markers.put(JSONObject()
                .put("time", anchor.openTimeMs / 1000L)
                .put("position", if (isHigh) "aboveBar" else "belowBar")
                .put("color", color)
                .put("shape", if (annotation.annotationType == AiAnnotationType.MSS ||
                    annotation.annotationType == AiAnnotationType.BOS ||
                    annotation.annotationType == AiAnnotationType.CHOCH) {
                    if (annotation.direction == MarketBias.BULLISH) "arrowUp" else "arrowDown"
                } else "circle")
                .put("text", "[${annotation.timeframeRole.shortLabel}] ${annotation.label.take(22)}"))
        }

        val levels = listOfNotNull(annotation.price, annotation.priceLow, annotation.priceHigh)
            .filter { it.isFinite() }.distinct()
        levels.forEachIndexed { index, level ->
            priceLines.put(JSONObject()
                .put("price", level)
                .put("color", color)
                .put("title", "${annotation.label.take(16)} ${if (levels.size > 1) index + 1 else ""}".trim())
                .put("style", 2)
                .put("width", if (isZone) 1 else 2))
        }
    }

    savedDrawings.forEach { drawing ->
        val color = "#%06X".format(drawing.colorHex and 0xFFFFFF)
        val levels = when (drawing.drawingType.uppercase()) {
            "HORIZONTAL_LINE" -> listOf(drawing.price1)
            "RECTANGLE", "TRENDLINE" -> listOfNotNull(drawing.price1, drawing.price2)
            "FIBONACCI" -> {
                val end = drawing.price2 ?: drawing.price1
                val ratios = listOf(0.0, 0.236, 0.382, 0.5, 0.618, 0.705, 0.786, 1.0)
                ratios.map { drawing.price1 + (end - drawing.price1) * it }
            }
            else -> listOf(drawing.price1)
        }
        levels.filter { it.isFinite() }.forEachIndexed { index, level ->
            priceLines.put(JSONObject()
                .put("price", level)
                .put("color", color)
                .put("title", (drawing.label.ifBlank { drawing.drawingType.replace('_', ' ') }).take(16) +
                    if (levels.size > 1) " ${index + 1}" else "")
                .put("style", 0)
                .put("width", 1))
        }
    }

    if (bidPrice != null && bidPrice > 0.0 && bidPrice.isFinite()) {
        priceLines.put(JSONObject()
            .put("price", bidPrice)
            .put("color", "#38bdf8")
            .put("title", "BID")
            .put("style", 0)
            .put("width", 1))
    }

    return JSONObject()
        .put("symbol", symbol)
        .put("timeframe", timeframeCode)
        .put("candles", bars)
        .put("markers", markers)
        .put("priceLines", priceLines)
        .toString()
}

private const val CHART_HTML = """
<!doctype html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no">
<style>
html,body,#chart{margin:0;width:100%;height:100%;overflow:hidden;background:#0b1120}
#chart{position:absolute;inset:0}
#status{position:absolute;z-index:2;left:10px;top:8px;color:#94a3b8;font:11px sans-serif;pointer-events:none}
#attribution{position:absolute;z-index:2;left:8px;bottom:3px;font:9px sans-serif;color:#64748b;opacity:.85}
#attribution a{color:#94a3b8;text-decoration:none}
</style>
<script src="https://unpkg.com/lightweight-charts@5.0.8/dist/lightweight-charts.standalone.production.js"></script>
</head>
<body>
<div id="chart"></div><div id="status">Waiting for live candles…</div>
<div id="attribution">Charts by <a href="https://www.tradingview.com/">TradingView</a> · Lightweight Charts™</div>
<script>
(function(){
  const status=document.getElementById('status');
  if(!window.LightweightCharts){status.textContent='Chart library unavailable · Check internet connection';return;}
  const L=window.LightweightCharts;
  const host=document.getElementById('chart');
  const chart=L.createChart(host,{
    autoSize:true,
    layout:{background:{type:'solid',color:'#0b1120'},textColor:'#aab6c8',fontFamily:'Arial',fontSize:11},
    grid:{vertLines:{color:'rgba(148,163,184,.08)'},horzLines:{color:'rgba(148,163,184,.10)'}},
    rightPriceScale:{borderColor:'rgba(148,163,184,.22)',scaleMargins:{top:.08,bottom:.12}},
    timeScale:{borderColor:'rgba(148,163,184,.22)',timeVisible:true,secondsVisible:false,rightOffset:5,barSpacing:7},
    crosshair:{mode:L.CrosshairMode.Normal,vertLine:{color:'#64748b',width:1,style:2},horzLine:{color:'#64748b',width:1,style:2}},
    handleScroll:{mouseWheel:true,pressedMouseMove:true,horzTouchDrag:true,vertTouchDrag:false},
    handleScale:{mouseWheel:true,pinch:true,axisPressedMouseMove:true}
  });
  const candles=chart.addSeries(L.CandlestickSeries,{
    upColor:'#16a34a',downColor:'#ef4444',borderUpColor:'#16a34a',borderDownColor:'#ef4444',
    wickUpColor:'#22c55e',wickDownColor:'#f87171'
  });
  let markerPlugin=null, priceLines=[];
  let firstData=true;
  window.renderMarketData=function(data){
    if(!data || !Array.isArray(data.candles)) return;
    candles.setData(data.candles);
    if(markerPlugin){markerPlugin.setMarkers(data.markers||[]);}
    else if(typeof L.createSeriesMarkers==='function'){markerPlugin=L.createSeriesMarkers(candles,data.markers||[]);}
    priceLines.forEach(line=>{try{candles.removePriceLine(line);}catch(e){}});
    priceLines=[];
    (data.priceLines||[]).forEach(line=>{
      if(Number.isFinite(line.price)){
        priceLines.push(candles.createPriceLine({
          price:line.price,color:line.color||'#94a3b8',lineWidth:line.width||1,
          lineStyle:line.style===undefined?2:line.style,axisLabelVisible:true,title:line.title||''
        }));
      }
    });
    status.textContent=(data.symbol||'')+' · '+(data.timeframe||'')+' · '+data.candles.length+' candles';
    if(firstData && data.candles.length){chart.timeScale().fitContent();firstData=false;}
  };
  window.addEventListener('resize',()=>chart.timeScale().fitContent());
})();
</script>
</body>
</html>
"""
