package com.speedtrader

// =====================================================================================
//  NOTICIAS (EUA, em ingles) - economia e mercado cripto
//  Le feeds RSS publicos (sem login, sem chave), mede o sentimento de cada manchete
//  no proprio celular e gera um "score de noticias" de -1 (muito negativo) a +1.
//  Atualiza a cada 30 minutos.
// =====================================================================================

import android.content.Context
import android.util.Xml
import androidx.room.Entity
import androidx.room.PrimaryKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

const val NEWS_EVERY = 30 * 60_000L   // reavalia as noticias a cada 30 min
const val HOUR = 3_600_000L

@Entity
data class NewsItem(
    @PrimaryKey val id: String,
    val title: String,
    val source: String,
    val link: String,
    val published: Long,
    val score: Double,     // -1..+1
    val impact: Boolean,   // noticia de alto impacto (Fed, CPI, SEC, ETF, hack...)
    val crypto: Boolean,   // cripto (true) ou economia/macro (false)
    val fetched: Long
)

/** Sinal usado pelo robo. alert: -1 alerta negativo, +1 positivo, 0 nenhum. */
data class NewsSignal(val score: Double, val alert: Int, val validFrom: Long)

fun newsLabel(s: Double) = when {
    s <= -0.5 -> "Muito negativo"
    s <= -0.15 -> "Negativo"
    s < 0.15 -> "Neutro"
    s < 0.5 -> "Positivo"
    else -> "Muito positivo"
}

fun newsSignal(a: Account, now: Long = System.currentTimeMillis()): NewsSignal? {
    if (a.newsCount == 0 || now - a.newsUpdate > 2 * HOUR) return null
    val alert = if (now - a.newsAlertTime <= 2 * HOUR) a.newsAlertDir else 0
    return NewsSignal(a.newsScore, alert, now - 35 * 60_000L)
}

/** O que as noticias estao fazendo com as decisoes do robo agora. */
fun newsStance(a: Account): String {
    val s = newsSignal(a) ?: return "Sem dados de notícias recentes — o robô usa só a análise técnica."
    val p = PROFILES[a.profile]
    return when {
        s.score <= p.newsExit || (s.alert < 0 && a.profile < 2) -> "Notícias muito negativas: compras BLOQUEADAS e posição aberta é FECHADA."
        s.alert < 0 || s.score <= p.newsBlock -> "Notícias negativas: compras BLOQUEADAS."
        s.score >= p.newsBonus -> "Notícias positivas: +1 ponto de confirmação e posição maior."
        s.score <= -0.15 -> "Notícias levemente negativas: −1 ponto, posição menor e stop protegido."
        else -> "Notícias neutras: decisões seguem a análise técnica."
    }
}

object News {
    data class Feed(val name: String, val url: String, val crypto: Boolean)

    private const val GN = "https://news.google.com/rss/search?hl=en-US&gl=US&ceid=US:en&q="
    val FEEDS = listOf(
        Feed("Google News", GN + "bitcoin+OR+crypto+when:1d", true),
        Feed("Google News", GN + "%22federal+reserve%22+OR+inflation+OR+CPI+OR+%22jobs+report%22+OR+%22treasury+yields%22+when:1d", false),
        Feed("CoinDesk", "https://www.coindesk.com/arc/outboundfeeds/rss/", true),
        Feed("Cointelegraph", "https://cointelegraph.com/rss", true),
        Feed("Decrypt", "https://decrypt.co/feed", true),
        Feed("CNBC Economy", "https://www.cnbc.com/id/20910258/device/rss/rss.html", false),
        Feed("CNBC Finance", "https://www.cnbc.com/id/10000664/device/rss/rss.html", false),
        Feed("MarketWatch", "https://feeds.content.dowjones.io/public/rss/mw_topstories", false),
        Feed("Yahoo Finance", "https://finance.yahoo.com/news/rssindex", false)
    )

    private val CRYPTO = Regex("\\b(bitcoin|btc|crypto|cryptocurrenc\\w*|ether|ethereum|stablecoins?|blockchain|coinbase|binance|microstrategy|saylor|solana|xrp|digital assets?|spot etf)\\b")
    private val MACRO = Regex("\\b(fed|fomc|powell|federal reserve|inflation|cpi|pce|interest rates?|rate cuts?|rate hikes?|jobs|payrolls|unemployment|treasur(y|ies)|yields?|dollar|recession|gdp|tariffs?|nasdaq|s&p|dow|wall street|stocks?|economy|economic)\\b")

    private fun fetch(url: String): String? = runCatching {
        val con = URL(url).openConnection() as HttpURLConnection
        con.connectTimeout = 8_000
        con.readTimeout = 12_000
        con.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) SpeedTrader/1.0")
        try {
            if (con.responseCode == 200) con.inputStream.bufferedReader().use { it.readText() } else null
        } finally {
            con.disconnect()
        }
    }.getOrNull()

    private fun parseDate(s: String, now: Long): Long {
        val t = s.trim().replace(" EST", " -0500").replace(" EDT", " -0400")
            .replace(" PST", " -0800").replace(" PDT", " -0700").replace(" UTC", " GMT")
        return runCatching { ZonedDateTime.parse(t, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
            .recoverCatching { OffsetDateTime.parse(t).toInstant().toEpochMilli() }
            .getOrDefault(now)
    }

    private fun clean(s: String) = s.replace(Regex("<[^>]*>"), " ").replace("&amp;", "&").replace("&#39;", "'")
        .replace("&quot;", "\"").replace("&#8217;", "'").replace("&nbsp;", " ").replace(Regex("\\s+"), " ").trim()

    fun parse(xml: String, feed: Feed, now: Long): List<NewsItem> {
        val out = mutableListOf<NewsItem>()
        try {
            val p = Xml.newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            p.setInput(StringReader(xml))
            var inItem = false
            var title = ""; var link = ""; var date = ""; var desc = ""; var src = ""
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                val name = p.name?.lowercase()
                if (ev == XmlPullParser.START_TAG) {
                    if (name == "item" || name == "entry") {
                        inItem = true; title = ""; link = ""; date = ""; desc = ""; src = ""
                    } else if (inItem) {
                        when (name) {
                            "title" -> title = clean(p.nextText())
                            "link" -> { val href = p.getAttributeValue(null, "href"); link = href ?: p.nextText().trim() }
                            "pubdate", "published", "updated", "dc:date" -> if (date.isEmpty()) date = p.nextText()
                            "description", "summary" -> desc = clean(p.nextText())
                            "source" -> src = clean(p.nextText())
                        }
                    }
                } else if (ev == XmlPullParser.END_TAG && (name == "item" || name == "entry")) {
                    inItem = false
                    if (title.isNotEmpty()) {
                        var t = title
                        var source = src.ifEmpty { feed.name }
                        if (feed.name == "Google News" && t.contains(" - ")) {
                            source = t.substringAfterLast(" - "); t = t.substringBeforeLast(" - ")
                        }
                        val low = "$t. ${desc.take(300)}".lowercase()
                        val isCrypto = CRYPTO.containsMatchIn(low)
                        if (isCrypto || MACRO.containsMatchIn(low)) {
                            val (s1, imp1) = Sentiment.score(t.lowercase())
                            val (s2, _) = Sentiment.score(desc.take(300).lowercase())
                            out += NewsItem(
                                id = link.ifEmpty { t }, title = t, source = source, link = link,
                                published = parseDate(date, now), score = (s1 * 0.75 + s2 * 0.25).coerceIn(-1.0, 1.0),
                                impact = imp1, crypto = isCrypto, fetched = now
                            )
                        }
                    }
                }
                ev = p.next()
            }
        } catch (_: Exception) { }
        return out
    }

    data class Result(val score: Double, val count: Int, val bull: Int, val bear: Int, val alert: NewsItem?, val ok: Int)

    /** Baixa todas as fontes em paralelo, salva no banco e calcula o score agregado. */
    suspend fun refresh(dao: TradeDao, now: Long): Result {
        val raw = coroutineScope { FEEDS.map { f -> async(Dispatchers.IO) { f to fetch(f.url) } }.awaitAll() }
        val ok = raw.count { it.second != null }
        val seen = HashSet<String>()
        val items = raw.flatMap { (f, xml) -> if (xml == null) emptyList() else parse(xml, f, now) }
            .filter { now - it.published <= 24 * HOUR && it.published <= now + HOUR }
            .sortedByDescending { it.published }
            .filter { seen.add(it.title.lowercase().replace(Regex("[^a-z0-9]"), "").take(50)) }
        if (items.isNotEmpty()) dao.saveNews(items)
        dao.deleteOldNews(now - 3 * 24 * HOUR)
        return aggregate(dao.newsSince(now - 12 * HOUR), now, ok)
    }

    /** Media ponderada: noticias recentes, de alto impacto e de cripto pesam mais (Tetlock 2007). */
    fun aggregate(items: List<NewsItem>, now: Long, ok: Int): Result {
        var sw = 0.0
        var s = 0.0
        for (it in items) {
            val age = (now - it.published).coerceAtLeast(0) / HOUR.toDouble()
            val w = exp(-age / 4.0) * (if (it.impact) 2.0 else 1.0) * (if (it.crypto) 1.0 else 0.6)
            sw += w; s += w * it.score
        }
        val conf = min(1.0, sw / 4.0) // poucas noticias = sinal mais fraco
        val score = if (sw > 0) (s / sw * conf).coerceIn(-1.0, 1.0) else 0.0
        val alert = items.filter { it.impact && abs(it.score) >= 0.5 && now - it.published <= 2 * HOUR }
            .maxByOrNull { abs(it.score) }
        return Result(score, items.size, items.count { it.score > 0.1 }, items.count { it.score < -0.1 }, alert, ok)
    }

    fun fearGreed(): Pair<Int, String>? = runCatching {
        val o = JSONObject(fetch("https://api.alternative.me/fng/?limit=1")!!).getJSONArray("data").getJSONObject(0)
        o.getString("value").toInt() to o.getString("value_classification")
    }.getOrNull()
}

// =====================================================================================
//  ANALISE DE SENTIMENTO (no celular, sem IA externa)
//  Dicionario financeiro inspirado em Loughran & McDonald (2011) + regras de impacto
//  macro/cripto para o BTC + tratamento de negacao ("not", "fails to"...).
// =====================================================================================
object Sentiment {
    private class Rule(pattern: String, val w: Double, val impact: Boolean) { val re = Regex(pattern) }

    private val RULES = listOf(
        // ---- Macro EUA (efeito tipico no BTC)
        Rule("rate cuts?|cuts? (interest )?rates|cutting rates|dovish|easing cycle|pauses? (rate )?hikes", 2.0, true),
        Rule("rate hikes?|raises? (interest )?rates|hiking rates|hawkish|higher for longer|tightening", -2.0, true),
        Rule("inflation (cools|eases|slows|falls|drops|declines|moderates)|(cpi|pce|inflation) (lower|softer|cooler|below)", 2.0, true),
        Rule("inflation (heats|rises|jumps|accelerates|surges|sticky)|(cpi|pce|inflation) (higher|hotter|above)|hot(ter)? (cpi|inflation)", -2.0, true),
        Rule("recession|stagflation|layoffs|jobless claims (rise|jump)|unemployment (rises|jumps)", -1.5, true),
        Rule("(dollar|dxy|yields?) (surges?|jumps?|climbs?|rises?|soars?|spikes?)", -1.2, false),
        Rule("(dollar|dxy|yields?) (falls?|drops?|slides?|declines?|tumbles?|eases?|weakens?)", 1.2, false),
        Rule("tariffs?|trade war|sanctions", -1.0, true),
        Rule("government shutdown|debt ceiling|downgrade", -1.0, true),
        Rule("stimulus|quantitative easing|liquidity injection|\\bqe\\b", 1.5, true),
        // ---- Cripto
        Rule("etf (approval|approved)|approves? [a-z ]*etf", 2.5, true),
        Rule("etf inflows?|inflows? (into|to) [a-z ]*etf|record inflows", 1.8, true),
        Rule("etf outflows?|outflows? from [a-z ]*etf|record outflows", -1.8, true),
        Rule("sec (sues|charges)|lawsuit|crackdown|indicted|charged with|fraud|ponzi", -2.0, true),
        Rule("\\bban(s|ned|ning)?\\b|outlaws?", -2.0, true),
        Rule("hack(ed|ers?)?\\b|exploit(ed)?\\b|stolen|drained|breach", -2.5, true),
        Rule("bankrupt(cy)?|insolven(t|cy)|collapses?|halts? withdrawals", -2.5, true),
        Rule("liquidations?|liquidated", -1.0, false),
        Rule("all[- ]time high|record high|new high|\\bath\\b", 2.0, false),
        Rule("strategic (bitcoin )?reserve|buys? (more )?(bitcoin|btc)|adds? [a-z0-9 ,]*(btc|bitcoin)|accumulat(e|es|ing|ion)", 1.8, true),
        Rule("institutional (demand|adoption|buying)|adoption", 1.2, false),
        Rule("whales? (sell|dump)|miners? (sell|capitulat)|sell-?off|dump(s|ing)?\\b", -1.5, false),
        Rule("short squeeze|breakout|breaks? (above|out)", 1.2, false),
        Rule("breaks? below|breakdown|death cross", -1.2, false),
        Rule("golden cross", 1.0, false),
        Rule("regulatory clarity|bill passes|passes [a-z ]*bill|pro-crypto", 1.5, true)
    )

    private val POS = setOf(
        "gain", "gains", "rise", "rises", "rising", "rally", "rallies", "surge", "surges", "soar", "soars", "jump", "jumps",
        "climb", "climbs", "bullish", "optimism", "optimistic", "record", "beat", "beats", "upgrade", "inflows", "approve",
        "approved", "boost", "boosts", "recovery", "rebound", "rebounds", "strong", "growth", "breakout", "higher", "up", "rallying"
    )
    private val NEG = setOf(
        "fall", "falls", "drop", "drops", "decline", "declines", "slump", "slumps", "plunge", "plunges", "crash", "crashes",
        "bearish", "fear", "fears", "risk", "risks", "warn", "warns", "warning", "outflows", "fraud", "selloff",
        "weak", "loss", "losses", "tumble", "tumbles", "sink", "sinks", "concern", "concerns", "uncertainty", "slide",
        "slides", "lower", "down", "panic", "turmoil", "volatile", "pressure", "worst", "slips"
    )
    private val NEGATORS = setOf("not", "no", "never", "fails", "failed", "without", "denies", "denied", "unlikely", "isn't", "won't")

    private fun negated(words: List<String>, i: Int) = (maxOf(0, i - 3) until i).any { words[it] in NEGATORS }

    /** Retorna (score -1..+1, alto impacto?) para um texto em minusculas. */
    fun score(t: String): Pair<Double, Boolean> {
        if (t.isBlank()) return 0.0 to false
        var s = 0.0
        var impact = false
        for (r in RULES) {
            val m = r.re.find(t) ?: continue
            val before = t.substring(maxOf(0, m.range.first - 30), m.range.first).split(Regex("[^a-z']+")).filter { it.isNotEmpty() }
            val neg = before.takeLast(3).any { it in NEGATORS }
            s += if (neg) -r.w * 0.7 else r.w
            if (r.impact) impact = true
        }
        val words = t.split(Regex("[^a-z0-9']+")).filter { it.isNotEmpty() }
        words.forEachIndexed { i, w ->
            val v = when (w) { in POS -> 0.6; in NEG -> -0.6; else -> 0.0 }
            if (v != 0.0) s += if (negated(words, i)) -v else v
        }
        return (s / 3.0).coerceIn(-1.0, 1.0) to impact
    }
}

// usado pelo Repo para atualizar a conta apos ler as noticias
suspend fun refreshNewsInto(ctx: Context, dao: TradeDao, a: Account, now: Long): Account {
    val r = News.refresh(dao, now)
    val fg = News.fearGreed()
    var acc = a.copy(
        newsUpdate = now, newsOk = r.ok,
        fng = fg?.first ?: a.fng, fngLabel = fg?.second ?: a.fngLabel
    )
    if (r.count > 0) acc = acc.copy(newsScore = r.score, newsCount = r.count, newsBull = r.bull, newsBear = r.bear)
    val al = r.alert
    if (al != null && al.id != a.newsAlertKey) {
        acc = acc.copy(
            newsAlertKey = al.id, newsAlert = al.title, newsAlertDir = if (al.score > 0) 1 else -1,
            newsAlertTime = al.published
        )
        Notifier.alert(ctx, al)
    }
    return acc
}
