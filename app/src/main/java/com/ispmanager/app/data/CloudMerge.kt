package com.ispmanager.app.data

import org.json.JSONObject

/** Compare a local edit with its last verified server value, never with a guessed current value. */
internal object CloudMerge {
    enum class Decision { APPLY, SEND, CONFLICT }
    fun decide(dirty:Boolean,local:Any?,known:Boolean,base:Any?,remote:Any?):Decision {
        if(local==remote)return Decision.APPLY
        if(!dirty)return if(!known&&remote==null&&local!=null)Decision.SEND else Decision.APPLY
        return if((known&&base==remote)||(!known&&remote==null))Decision.SEND else Decision.CONFLICT
    }
    fun pack(value:Any?)=JSONObject().put("value",value?:JSONObject.NULL).toString()
    fun unpack(text:String?):Any? {
        if(text==null)return null
        val obj=JSONObject(text)
        require(obj.has("value"))
        return if(obj.isNull("value"))null else obj.get("value")
    }
}
