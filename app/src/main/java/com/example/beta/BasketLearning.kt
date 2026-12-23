package com.example.beta

import android.content.Context
import org.json.JSONObject
import java.util.UUID

/** No grocery text, order ID, address, token, price or catalogue ID can be supplied here. */
internal class BasketEvent private constructor(val basket: String,val kind: String,val key: String,val fields: Map<String,Any>) {
    init { require(uuid4(basket)) }
    fun payload(eventId: String): JSONObject = JSONObject(fields).put("basketId",basket)
        .put("eventId",eventId).put("kind",kind).put("consent",true)
    companion object {
        fun uuid4(s:String) = runCatching { UUID.fromString(s).let { it.version()==4 && it.variant()==2 && it.toString()==s } }.getOrDefault(false)
        fun review(basket:String, review:String, base:String?=null):BasketEvent {
            require(uuid4(review) && (base==null || uuid4(base) && base!=review))
            return BasketEvent(basket,if(base==null)"review_shown" else "revision_applied","review:$review",
                if(base==null)mapOf("reviewId" to review) else mapOf("reviewId" to review,"baseReviewId" to base))
        }
        fun requested(basket:String,request:String):BasketEvent {
            require(uuid4(request))
            return BasketEvent(basket,"revision_requested","requested:$request",emptyMap())
        }
        fun wrong(basket:String,review:String,row:Int,reason:String):BasketEvent {
            require(uuid4(review) && row in 0..24 && reason in setOf("product","brand","size","quantity","diet","other"))
            return BasketEvent(basket,"wrong_selection","wrong:$review:$row:$reason",mapOf("reviewId" to review,"rowIndex" to row,"reason" to reason))
        }
        fun vote(basket:String,stage:String,rating:String,instance:String?=null):BasketEvent {
            require(stage in setOf("confirmed_order","verified_cart") && rating in setOf("up","down") &&
                (instance==null || stage=="confirmed_order" && uuid4(instance)))
            return BasketEvent(basket,"rating","vote:$basket:$stage"+(instance?.let{":$it"}?:""),
                mapOf("stage" to stage,"rating" to rating))
        }
    }
}

/** Small private retry queue of coarse, explicitly consented events. Never persist an edit proof or item text. */
internal object BasketLearning {
    private const val PREFS="basket_feedback_v1"
    private const val TTL=7L*24*60*60*1000
    private val pending=mutableSetOf<String>()
    private val lock=Any()
    private fun prefs(c:Context)=c.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
    fun enabled(c:Context)=prefs(c).getLong("testerUntil",0)-System.currentTimeMillis()/1000 in 1..604800L
    fun allowUntil(c:Context,until:Long){ prefs(c).edit().putLong("testerUntil",until).apply() }
    fun stop(c:Context){synchronized(lock){
        val p=prefs(c);val ed=p.edit().remove("testerUntil").putBoolean("stopping",true)
        p.all.filterKeys{it.startsWith("event:requested:") || it.startsWith("event:review:")}.keys.forEach(ed::remove)
        ed.commit()
    }}
    fun stopping(c:Context)=prefs(c).getBoolean("stopping",false)
    fun stopped(c:Context){prefs(c).edit().remove("stopping").apply()}
    fun clear(c:Context){ synchronized(lock){ prefs(c).edit().clear().commit(); pending.clear() } }
    fun uuid()=UUID.randomUUID().toString()
    fun rating(c:Context,basket:String,stage:String,instance:String?):Pair<String,Boolean>?{
        val key="event:"+BasketEvent.vote(basket,stage,"up",instance).key
        return runCatching{val o=JSONObject(prefs(c).getString(key,null)?:return null)
            o.getJSONObject("body").getString("rating") to o.optBoolean("sent")}.getOrNull()
    }
    fun send(c:Context,e:BasketEvent,explicit:Boolean=false,result:((Boolean)->Unit)?=null) {
        if(!explicit && !enabled(c))return
        val p=prefs(c); val key="event:"+e.key
        val item=synchronized(lock){
            val now=System.currentTimeMillis()
            val entries=p.all.filterKeys{it.startsWith("event:")}.mapValues { (_,v)->runCatching{JSONObject(v as String)}.getOrNull() }
            val evict=entries.filterValues{it==null || now-it.optLong("at") !in 0..TTL}.keys.toMutableSet()
            if(key !in entries && entries.size-evict.size>=128) {
                val oldest=entries.filterKeys{it !in evict && it !in pending}.minByOrNull{it.value!!.optLong("at")}
                if(oldest==null){result?.invoke(false);return};evict.add(oldest.key)
            }
            val saved=entries[key]?.takeIf{key !in evict}
            if(saved!=null && e.kind=="rating" && saved.getJSONObject("body").optString("rating")!=e.fields["rating"]){
                result?.invoke(false);return
            }
            val r=saved ?: JSONObject().put("at",now).put("body",e.payload(uuid()).put("appVersionCode",BuildConfig.VERSION_CODE))
            val ed=p.edit(); evict.forEach(ed::remove)
            if(saved==null) ed.putString(key,r.toString())
            if(!ed.commit()){result?.invoke(false);return}
            r
        }
        deliver(c,key,item,result)
    }
    fun retry(c:Context) {
        val now=System.currentTimeMillis()
        if(stopping(c)) SwiggyMcpClient.stopLearning(c){r->if(r is SwiggyMcpClient.SwiggyMcpResult.Success && r.value)stopped(c)}
        prefs(c).all.filterKeys{it.startsWith("event:")}.entries.take(128).forEach{(key,v)->
            val r=runCatching{JSONObject(v as String)}.getOrNull()
            if(r==null || now-r.optLong("at") !in 0..TTL) prefs(c).edit().remove(key).apply()
            else if(!r.optBoolean("sent")) deliver(c,key,r,null)
        }
    }
    private fun deliver(c:Context,key:String,record:JSONObject,result:((Boolean)->Unit)?) {
        if(record.optBoolean("sent")){result?.invoke(true);return}
        if(!synchronized(lock){pending.add(key)}){result?.invoke(false);return}
        SwiggyMcpClient.sendBasketFeedback(c.applicationContext,record.getJSONObject("body")){r->
            val ok=r is SwiggyMcpClient.SwiggyMcpResult.Success && r.value
            synchronized(lock){
                pending.remove(key)
                val p=prefs(c)
                if(ok && p.getString(key,null)==record.toString()) p.edit().putString(key,record.put("sent",true).toString()).apply()
            }
            result?.invoke(ok)
        }
    }
    // Random UUIDs only. Store checkout attempt locally, never send the provider's order ID.
    fun bindCheckout(c:Context,attempt:String,basket:String?){
        if(!BasketEvent.uuid4(attempt))return
        prefs(c).edit().putString("attempt",attempt).putString("checkoutBasket",basket?.takeIf(BasketEvent::uuid4)?:uuid())
            .putString("ratingInstance",uuid()).apply()
    }
    fun checkoutBasket(c:Context,attempt:String):Pair<String,String>? {
        if(!BasketEvent.uuid4(attempt))return null
        val p=prefs(c)
        if(p.getString("attempt",null)!=attempt) bindCheckout(c,attempt,null)
        val basket=p.getString("checkoutBasket",null)?.takeIf(BasketEvent::uuid4)?:return null
        val instance=p.getString("ratingInstance",null)?.takeIf(BasketEvent::uuid4)?:return null
        return basket to instance
    }
}
