package com.example.beta

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Offline rendering of a captured synthetic backend receipt. No account, gateway, HTTP or cart. */
@RunWith(AndroidJUnit4::class)
class CountedShelfSyntheticReviewPhoneTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val frozenMain = "104e5ad8f36057d2ffddd9f5e5488170ab76b5905563264121be60c9cf622110"
    private data class Gold(val source: String, val count: Int, val outer: String, val listing: String, val unit: Long)
    private data class Case(val source: String, val body: String, val gold: List<Gold>, val subtotal: Long)

    private fun JsonValue.fields(vararg names: String) =
        (this as JsonValue.Obj).members.also { require(it.keys == names.toSet()) }
    private fun Map<String,JsonValue>.text(k: String) = (getValue(k) as JsonValue.Str).value
    private fun Map<String,JsonValue>.number(k: String) = (getValue(k) as JsonValue.Num).raw.toLong()
    private fun safe(s: String, max: Int) = s.length in 1..max && s.isNotBlank() &&
        s.codePoints().noneMatch { Character.isISOControl(it) || Character.getType(it) in
            setOf(Character.FORMAT.toInt(), Character.SURROGATE.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt()) } &&
        !s.contains("://") && !s.contains('@')

    private fun decode(encoded: String): Case {
        require(encoded.length in 1..65000 && encoded.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it=='-' || it=='_' })
        val input = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val bytes = if (input.size >= 2 && input[0]==0x1f.toByte() && input[1]==0x8b.toByte()) {
            GZIPInputStream(input.inputStream()).use { gz ->
                val out=ByteArrayOutputStream()
                val buf=ByteArray(2048)
                while (true) { val n=gz.read(buf); if(n<0) break; require(out.size()+n<=65536); out.write(buf,0,n) }
                out.toByteArray()
            }
        } else input
        // Exact captured byte streams (before optional transport compression), each graded off-phone.
        val pin=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        require(pin in setOf("8b83afa632dd9c5f71a335e7d9be69180b0b430ac663253555c734ac1f02dc0c",
            "86640587ab9226987a1c7c71317403a76c5d81ac9b4a1c9fafb9c38439c29980")) { "Unrecognized synthetic receipt" }
        val json=Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        val record=JsonParser(json).parseStrict().fields("source","body","expected","subtotal_paise")
        val source=record.text("source")
        require(safe(source,4000))
        val gold=(record.getValue("expected") as JsonValue.Arr).items.map {
            val f=it.fields("source","count","outer","listing","unit_paise")
            val count=f.number("count").also { n->require(n in 1..20) }.toInt()
            Gold(f.text("source"),count,f.text("outer"),f.text("listing"),f.number("unit_paise")).also { g ->
                require(safe(g.source,500) && source.indexOf(g.source)>=0 && source.indexOf(g.source)==source.lastIndexOf(g.source) &&
                    safe(g.listing,345) && g.outer.matches(Regex("[a-z]{2,12}")) && g.unit in 1..100_000_000)
            }
        }
        require(gold.size in 1..20 && gold.map { it.source }.distinct().size==gold.size)
        val subtotal=record.number("subtotal_paise")
        require(subtotal==gold.sumOf { it.unit*it.count })
        return Case(source,record.text("body"),gold,subtotal)
    }

    private fun rupees(p: Long) = "₹"+BigDecimal.valueOf(p,2).stripTrailingZeros().toPlainString()
    private val prefix = Regex("[\\s,;:]*((?:and|aur|mujhe|please)\\s+)*", RegexOption.IGNORE_CASE)
    private val suffix = Regex("(?:\\s+(?:chahiye|le aana|please))?[\\s,;.!।]*", RegexOption.IGNORE_CASE)
    private fun owns(span: String, core: String): Boolean {
        val i=span.indexOf(core)
        return i>=0 && prefix.matches(span.substring(0,i)) && suffix.matches(span.substring(i+core.length))
    }

    private fun texts(v: View): List<TextView> = when(v) {
        is TextView -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else -> emptyList()
    }

    // A partially clipped line or ellipsized label is not proof of what the user saw.
    private fun waitVisible(what: String, select: (View)->TextView, expected: String) {
        val end=SystemClock.elapsedRealtime()+4000
        do {
            var ready=false
            var problem: Throwable?=null
            inst.runOnMainSync {
                try {
                    val window=WindowInspector.getGlobalWindowViews().singleOrNull { w ->
                        w.isShown && w.findViewById<TextView>(R.id.swiggyStepTitle)?.text=="Review your basket" }
                    if(window!=null) {
                        val v=select(window)
                        check(v.text.toString()==expected) { "Unexpected text at $what" }
                        if(v.width>0 && v.height>0) {
                            val bounds=Rect(0,0,v.width,v.height)
                            v.requestRectangleOnScreen(Rect(bounds),true)
                            val visible=Rect()
                            val layout=v.layout
                            ready=v.isShown && v.getLocalVisibleRect(visible) && visible.contains(bounds) &&
                                layout!=null && layout.lineCount>0 && (0 until layout.lineCount).all { layout.getEllipsisCount(it)==0 }
                        }
                    }
                } catch(t:Throwable) { problem=t }
            }
            problem?.let { throw it }
            if(ready) return
            SystemClock.sleep(35)
        } while(SystemClock.elapsedRealtime()<end)
        error("Synthetic review did not visibly render $what")
    }

    @Test fun frozenPricedBasketRendersOffline() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaSyntheticReview")=="true")
        require(args.keySet()==setOf("class","betaSyntheticReview","betaSyntheticRecord") &&
            args.getString("class")==javaClass.name+"#frozenPricedBasketRendersOffline")
        val target=inst.targetContext
        val info=target.packageManager.getPackageInfo(target.packageName,0)
        check(target.packageName=="live.betaapp.android" && info.versionName=="0.3.4" &&
            target.applicationInfo.splitSourceDirs.isNullOrEmpty())
        val digest=MessageDigest.getInstance("SHA-256")
        File(target.applicationInfo.sourceDir).inputStream().buffered().use { stream ->
            val buf=ByteArray(65536)
            while(true) { val n=stream.read(buf); if(n<0) break; digest.update(buf,0,n) }
        }
        check(digest.digest().joinToString("") { "%02x".format(it) }==frozenMain &&
            BuildConfig.BETA_INTENT_INTERPRETED_ENABLED && !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED &&
            CountedShelfReview.enabled(BuildConfig.DEBUG,BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED,AppConfig.backendBaseUrl))
        val c=decode(requireNotNull(args.getString("betaSyntheticRecord")))
        val rows=CountedShelfReview.parse(c.body,c.source)
        check(rows.size==c.gold.size)
        rows.zip(c.gold).forEach { (row,g) ->
            check(owns(row.source,g.source) && row.state==CountedShelfReview.State.PRICED &&
                row.count==g.count && row.outer==g.outer && row.listing==g.listing && row.paise==g.unit)
        }
        val scenario=ActivityScenario.launch(ComponentActivity::class.java)
        var dialog: SwiggyOrderStepDialog?=null
        try {
            scenario.onActivity { host ->
                dialog=SwiggyOrderStepDialog(host).also { it.show(CountedShelfReview.screen(rows) {}) }
            }
            for ((i,g) in c.gold.withIndex()) {
                fun field(window: View, index: Int): TextView {
                    val cards=window.findViewById<ViewGroup>(R.id.swiggyStepItems)
                    check(cards.childCount==c.gold.size)
                    val card=texts(cards.getChildAt(i))
                    check(card.size==3 && card.none { it is Button })
                    return card[index]
                }
                waitVisible("row ${i+1} source",{ field(it,0) },"You asked for: ${rows[i].source}")
                waitVisible("row ${i+1} state",{ field(it,1) },"Priced listing")
                val detail="Requested count: ${g.count} · ${g.outer}\nShop sells: ${g.listing}\n"+
                    "${rupees(g.unit)} each · ${rupees(g.count*g.unit)} for ${g.count}"
                waitVisible("row ${i+1} details",{ field(it,2) },detail)
            }
            waitVisible("disabled Add control",{ w->w.findViewById<Button>(R.id.swiggyStepPrimary).also {
                check(!it.isEnabled && !it.isClickable) } },"Add to cart")
            val summary="Priced item subtotal: ${rupees(c.subtotal)}. Priced items: ${rows.size} of ${rows.size}."
            waitVisible("subtotal",{ it.findViewById(R.id.swiggyStepMessage) },summary)
            inst.sendStatus(0,Bundle().apply { putString("synthetic_review",
                "physical_render_only rows=${rows.size} priced=${rows.size} subtotal_paise=${c.subtotal} cart=0") })
        } finally {
            scenario.onActivity { dialog?.dismiss() }
            scenario.close()
        }
    }
}
