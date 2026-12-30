package com.ispmanager.app.ui

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.ispmanager.app.data.CardCodec
import com.ispmanager.app.data.accountFile
import com.ispmanager.app.data.parsePrice
import org.json.JSONArray
import org.json.JSONObject

/** The pending batch contains credentials. Never put it in plaintext sync or ordinary preferences. */
internal class CardDraftStore(context:Context,routerId:String) {
    private val prefs=EncryptedSharedPreferences.create(context,context.accountFile("card_draft_v1_"+routerId),
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    fun read():CardDraft?=prefs.getString("draft",null)?.let{decodeCardDraft(JSONObject(it))}
    fun save(draft:CardDraft) {
        check(prefs.edit().putString("draft",encodeCardDraft(draft).toString()).commit()){"Card draft was not saved"}
    }
    fun clear() {
        check(prefs.edit().remove("draft").commit()){"Card draft could not be cleared"}
    }
}

internal fun validateCardSpec(s:CardSpec) {
    require(s.profile.isNotBlank() && s.count in 1..500 && s.nameLen in 3..12 &&
        s.nameMode in 0..2 && s.passMode in 0..2 && s.passMode2 in 0..2 &&
        (s.passMode!=1 || s.passLen in 3..12) && s.prefix.matches(Regex("[A-Za-z0-9_.-]{0,6}"))) {
        "Check card count, code length and prefix (letters, digits, _, ., -)"
    }
    CardCodec.encode(s.validity())
    require((s.limitHours==null || s.limitHours in 1..876000) &&
        (s.limitMb==null || s.limitMb in 1..100000000)){"Invalid usage limit"}
    require(s.price==s.price.trim() && s.price.toByteArray(Charsets.UTF_8).size<=48 &&
        (s.price.isBlank() || parsePrice(s.price,"¤")!=null)){"Invalid card price"}
    CardCodec.issuanceComment("20000101-000000-00000000-000",s.price,"code")
}

internal fun encodeCardDraft(d:CardDraft):JSONObject {
    validateCardSpec(d.spec)
    val s=d.spec
    return JSONObject().put("version",1).put("router",d.routerKey).put("batch",d.batch)
        .put("profile",s.profile).put("count",s.count).put("prefix",s.prefix).put("price",s.price)
        .put("nameLen",s.nameLen).put("nameMode",s.nameMode).put("passMode",s.passMode)
        .put("passLen",s.passLen).put("passMode2",s.passMode2).put("validityValue",s.validityValue).put("validityUnit",s.validityUnit)
        .put("limitHours",s.limitHours?:JSONObject.NULL).put("limitMb",s.limitMb?:JSONObject.NULL)
        .put("codes",JSONArray().apply{d.codes.forEach{put(JSONArray().put(it.first).put(it.second))}})
}

internal fun decodeCardDraft(o:JSONObject):CardDraft {
    require(o.getInt("version")==1)
    val spec=CardSpec(profile=o.getString("profile"),count=o.getInt("count"),prefix=o.getString("prefix"),
        price=o.getString("price"),nameLen=o.getInt("nameLen"),nameMode=o.getInt("nameMode"),passMode=o.getInt("passMode"),
        passLen=o.getInt("passLen"),passMode2=o.getInt("passMode2"),validityValue=o.getInt("validityValue"),
        validityUnit=o.getString("validityUnit"),limitHours=if(o.isNull("limitHours"))null else o.getInt("limitHours"),
        limitMb=if(o.isNull("limitMb"))null else o.getInt("limitMb"))
    validateCardSpec(spec)
    val batch=o.getString("batch")
    val binding=o.getString("router")
    require(batch.matches(Regex("[a-zA-Z0-9-]{1,64}")) && binding.matches(Regex("[a-f0-9]{64}")))
    val arr=o.getJSONArray("codes")
    require(arr.length()==spec.count)
    val codes=(0 until arr.length()).map { i->
        val row=arr.getJSONArray(i)
        require(row.length()==2)
        val name=row.getString(0)
        val pass=row.getString(1)
        val suffix=name.removePrefix(spec.prefix)
        require(name.startsWith(spec.prefix) && suffix.length==spec.nameLen && suffix.all{it in spec.nameChars()})
        require(when(spec.passMode){0->pass==name;1->pass.length==spec.passLen && pass.all{it in spec.passChars()};else->pass.isEmpty()})
        name to pass
    }
    require(codes.map{it.first}.distinct().size==codes.size)
    return CardDraft(spec,batch,codes,binding)
}
