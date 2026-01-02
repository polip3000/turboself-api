package fr.algorythmice.turboselfapi

import android.os.Build
import androidx.annotation.RequiresApi
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.*

class TurboCache {
    val etats = mutableMapOf<String, Map<String, Any>>()
    var hoteId: String = ""

    fun setEtats(dctEtats: Map<String, Map<String, Any>>) {
        etats.clear()
        etats.putAll(dctEtats)
    }
}

class TurbApi(
    username: String?,
    password: String?,
) {

    private val cache = TurboCache()

    private val client = HttpClient(CIO) {

        install(HttpCookies) {
            storage = AcceptAllCookiesStorage()
        }

        install(ContentNegotiation) {
            json()
        }

        install(Logging) {
            logger = Logger.ANDROID
            level = LogLevel.ALL
        }

        defaultRequest {
            header(HttpHeaders.UserAgent, "Mozilla/5.0 (Android) TurboSelfApp/1.0")
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
    }

    private val connexionInfos = mutableMapOf(
        "__LASTFOCUS" to "",
        "__EVENTTARGET" to "",
        "__EVENTARGUMENT" to "",
        "__VIEWSTATE" to "",
        "__VIEWSTATEGENERATOR" to "",
        "__EVENTVALIDATION" to "",
        "ctl00\$cntForm\$txtLogin" to (username ?: ""),
        "ctl00\$cntForm\$txtMotDePasse" to (password ?: ""),
        "ctl00\$cntForm\$ssoUser" to "",
        "ctl00\$cntForm\$btnConnexion" to "Connexion"
    )

    // ==================== HTTP ====================

    private suspend fun get(url: String): String = client.get(url).bodyAsText()

    private suspend fun post(
        url: String,
        data: Map<String, String>? = null,
        json: JsonObject? = null
    ): String = client.post(url) {
        header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded)
        when {
            data != null -> {
                setBody(FormDataContent(Parameters.build {
                    data.forEach { (k, v) -> append(k, v) }
                }))
            }
            json != null -> {
                contentType(ContentType.Application.Json)
                setBody(json)
            }
        }
    }.bodyAsText()

    // ==================== LOGIN ====================

    suspend fun initLogin() {
        updateInfosConnexion()
        if (!login()) throw Exception("Login ou Mot de Passe Incorrect")
    }

    private suspend fun updateInfosConnexion() {
        val html = get("https://espacenumerique.turbo-self.com/Connexion.aspx")
        val doc = Jsoup.parse(html)

        connexionInfos["__VIEWSTATE"] =
            doc.selectFirst("input#__VIEWSTATE")!!.attr("value")
        connexionInfos["__VIEWSTATEGENERATOR"] =
            doc.selectFirst("input#__VIEWSTATEGENERATOR")!!.attr("value")
        connexionInfos["__EVENTVALIDATION"] =
            doc.selectFirst("input#__EVENTVALIDATION")!!.attr("value")
    }

    private suspend fun login(): Boolean {
        val resp = post(
            "https://espacenumerique.turbo-self.com/Connexion.aspx",
            data = connexionInfos
        )
        return !resp.contains("mot de passe incorrect", ignoreCase = true)
    }

    // ==================== QR ====================

    suspend fun getQrPayload(): String {
        val html = get("https://espacenumerique.turbo-self.com/QrCode.aspx")
        val doc = Jsoup.parse(html)

        val input = doc.selectFirst(
            "input#ctl00_cntForm_qrCode, input[name=ctl00\$cntForm\$qrCode]"
        ) ?: throw Exception("Payload QR introuvable. HTML reçu : $html")

        return input.attr("value")
    }

    // ==================== ETATS ====================

    suspend fun getEtatDates(dates: List<String>): Map<String, Map<String, Any>> {
        val out = mutableMapOf<String, MutableMap<String, Any>>()
        val html = get("https://espacenumerique.turbo-self.com/ReserverRepas.aspx")
        val doc = Jsoup.parse(html)

        if (cache.hoteId.isEmpty()) {
            cache.hoteId = doc.selectFirst("input#ctl00_cntForm_hote_id")!!.attr("value")
        }

        dates.forEach { date ->
            try {
                val input = doc.selectFirst("input#$date")!!
                val borneId = input.parent()!!.parent()!!
                    .selectFirst("input[name=borne]")!!.attr("value")
                val weekNumber = input.parent()!!.parent()!!.parent()!!.parent()!!
                    .attr("value")
                val reserved = input.parent()!!.parent()!!
                    .selectFirst("input[name=nbRsv]")!!.attr("value").toInt() > 0

                out[date] = mutableMapOf(
                    "borneId" to borneId,
                    "weekNumber" to weekNumber,
                    "Reserved" to reserved
                )
            } catch (_: Exception) {}
        }

        cache.setEtats(out.mapValues { it.value.toMap() })

        return out
    }

    // ==================== DERESA ====================

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun deresaDates(dates: List<String>) {
        val pending = dates.toMutableList()

        while (pending.isNotEmpty()) {
            val nextRound = mutableListOf<String>()

            pending.forEach { date ->
                val state = cache.etats[date]
                if (state != null) {
                    val week = getWeekNumber(date)
                    val json = buildJsonObject {
                        putJsonObject("param") {
                            put("hoteId", cache.hoteId)
                            put("week", week)
                            put("day", date)
                            put("usage", "3")
                        }
                    }
                    post(
                        "https://espacenumerique.turbo-self.com/ServiceReservation.asmx/ClearReservation",
                        json = json
                    )
                } else nextRound.add(date)
            }

            if (nextRound.isNotEmpty()) {
                getEtatDates(nextRound)
            }
            pending.clear()
            pending.addAll(nextRound)
        }
    }

    // ==================== RESA ====================

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun resaDates(dates: List<String>): String {
        var result = "error"
        val pending = dates.toMutableList()

        while (pending.isNotEmpty()) {
            val nextRound = mutableListOf<String>()

            pending.forEach { date ->
                val state = cache.etats[date]
                if (state != null) {
                    val week = getWeekNumber(date)
                    val json = buildJsonObject {
                        putJsonObject("param") {
                            put("action", "plus")
                            put("hoteId", cache.hoteId)
                            put("day", date)
                            put("week", week)
                            put("borneId", state["borneId"]!!.toString())
                            put("usage", "3")
                        }
                    }

                    try {
                        val resp = post(
                            "https://espacenumerique.turbo-self.com/ServiceReservation.asmx/AddReservation",
                            json = json
                        )
                        result = Json.parseToJsonElement(resp).jsonObject["d"]?.jsonPrimitive?.content
                            ?: "error"
                    } catch (_: Exception) {}
                } else nextRound.add(date)
            }

            if (nextRound.isNotEmpty()) {
                getEtatDates(nextRound)
            }
            pending.clear()
            pending.addAll(nextRound)
        }

        return result
    }

    // ==================== OPERATIONS ====================

    suspend fun getOperations(): List<List<String>> {
        val html = get("https://espacenumerique.turbo-self.com/Accueil.aspx")
        val doc = Jsoup.parse(html)
        val table = doc.selectFirst("table#ctl00_cntForm_gdvHistorique")!!

        return table.select("tr").drop(1).map {
            val tds = it.select("td")
            listOf(
                tds[0].text().replace('\u00A0', ' '),
                tds[1].ownText(),
                tds[1].selectFirst("span")!!.text()
            )
        }
    }

    // ==================== SOLDE ====================

    suspend fun getSolde(): Pair<Double, String> {
        val html = get("https://espacenumerique.turbo-self.com/CrediterCompte.aspx")
        val doc = Jsoup.parse(html)
        val txt = doc.selectFirst("div#divModeArgent span.prix")!!.text().trim()

        return txt.dropLast(1).replace(',', '.').toDouble() to txt.takeLast(1)
    }

    // ==================== UTILS ====================

    @RequiresApi(Build.VERSION_CODES.O)
    private fun getWeekNumber(date: String): Int {
        val formatter = DateTimeFormatter.ofPattern("ddMMyyyy")
        val d = LocalDate.parse(date, formatter)
        return d.get(WeekFields.of(Locale.FRANCE).weekOfWeekBasedYear())
    }

    fun close() {
        client.close()
    }
}
