package com.ispmanager.app.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.*
import java.util.UUID

internal object RootTrust {
    const val digest="96BCEC06264976F37460779ACF28C5A7CFE8A3C0AAE11A8FFCEE05C0BDDF08C6"
    // Public ISRG Root X1, https://letsencrypt.org/certs/isrgrootx1.pem
    val pem="""
-----BEGIN CERTIFICATE-----
MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw
TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh
cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4
WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu
ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY
MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc
h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF+
0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX6U
A5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq+sW
T8KOEUt+zwvo/7V3LvSye0rgTBIlDHCNAymg4VMk7BPZ7hm/ELNKjD+Jo2FR3qyH
B5T0Y3HsLuJvW5iB4YlcNHlsdu87kGJ55tukmi8mxdAQ4Q7e2RCOFvu396j3x+UC
B5iPNgiV5+I3lg02dZ77DnKxHZu8A/lJBdiB3QW0KtZB6awBdpUKD9jf1b0SHzUv
KBds0pjBqAlkd25HN7rOrFleaJ1/ctaJxQZBKT5ZPt0m9STJEadao0xAH0ahmbWn
OlFuhjuefXKnEgV4We0+UXgVCwOPjdAvBbI+e0ocS3MFEvzG6uBQE3xDk3SzynTn
jh8BCNAw1FtxNrQHusEwMFxIt4I7mKZ9YIqioymCzLq9gwQbooMDQaHWBfEbwrbw
qHyGO0aoSCqI3Haadr8faqU9GY/rOPNk3sgrDQoo//fb4hVC1CLQJ13hef4Y53CI
rU7m2Ys6xt0nUW7/vGT1M0NPAgMBAAGjQjBAMA4GA1UdDwEB/wQEAwIBBjAPBgNV
HRMBAf8EBTADAQH/MB0GA1UdDgQWBBR5tFnme7bl5AFzgAiIyBpY9umbbjANBgkq
hkiG9w0BAQsFAAOCAgEAVR9YqbyyqFDQDLHYGmkgJykIrGF1XIpu+ILlaS/V9lZL
ubhzEFnTIZd+50xx+7LSYK05qAvqFyFWhfFQDlnrzuBZ6brJFe+GnY+EgPbk6ZGQ
3BebYhtF8GaV0nxvwuo77x/Py9auJ/GpsMiu/X1+mvoiBOv/2X/qkSsisRcOj/KK
NFtY2PwByVS5uCbMiogziUwthDyC3+6WVwW6LLv3xLfHTjuCvjHIInNzktHCgKQ5
ORAzI4JMPJ+GslWYHb4phowim57iaztXOoJwTdwJx4nLCgdNbOhdjsnvzqvHu7Ur
TkXWStAmzOVyyghqpZXjFaH3pO3JLF+l+/+sKAIuvtd7u+Nxe5AW0wdeRlN8NwdC
jNPElpzVmbUq4JUagEiuTDkHzsxHpFKVK7q4+63SM1N95R1NbdWhscdCb+ZAJzVc
oyi3B43njTOQ5yOf+1CceWxG1bQVs5ZufpsMljq4Ui0/1lvh+wjChP4kqKOJ2qxq
4RgqsahDYVvTH9w7jXbyLeiNdd8XM2w9U/t7y0Ff/9yi0GE44Za4rF2LN9d11TPA
mRGunUHBcnWEvgJBQl9nJEiU0Zsnvgc/ubhPgXRR4Xq37Z0j4r7g1SgEEzwxA57d
emyPxgcYxn/eR44/KJ4EBs+lVDR3veyJm+kXQ99b21/+jh5Xos1AnX5iItreGCc=
-----END CERTIFICATE-----
""".trim()+"\n"

    fun verify(data:String) {
        val cert=CertificateFactory.getInstance("X.509").generateCertificates(data.byteInputStream()).single() as X509Certificate
        val hash=MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02X".format(it) }
        require(hash==digest && cert.basicConstraints>=0)
        cert.checkValidity()
    }
    fun missing(detail:String)=detail.contains("no trusted CA certificate found",true)
    fun clockOK(o:JSONObject,now:Instant):Boolean {
        val value=LocalDateTime.parse(o.getString("date")+"T"+o.getString("time"))
        val offset=ZoneOffset.of(o.getString("gmt-offset"))
        return Duration.between(value.toInstant(offset),now).abs()<=Duration.ofMinutes(15)
    }
    private suspend fun probe(api:RouterApi) {
        checkedFetch(I18n.current==Lang.AR,modeDisabled={
            try {
                fetchDisabled(api.setupRead("/system/device-mode").toString())
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
              catch(_:RouterException){false}
              catch(_:SetupFailure){false}
              catch(_:org.json.JSONException){false}
        }) {
            api.call("POST","/tool/fetch",JSONObject().put("url","https://aramtek.tech/health")
            .put("output","none").put("check-certificate","yes"))
        }
    }
    private suspend fun roots(api:RouterApi)=api.objects(api.call("GET","/certificate?.proplist=.id,fingerprint,trusted"))
        .filter { it.optString("fingerprint").replace(":","").equals(digest,true) }

    suspend fun check(api:RouterApi,version:String,retryTrust:suspend ()->Boolean,approve:suspend ()->Boolean) {
        val clock=api.setupRead("/system/clock")
        if(runCatching { clockOK(clock,Instant.now()) }.getOrNull()==false)
            throw SetupFailure(tr("Check the phone and router clocks. Sync the time before retrying."))
        suspend fun verified():Boolean = try { probe(api); true } catch(e:RouterException) {
            if(!missing(e.message.orEmpty()) || e.code==401 || e.code==403)throw e
            false
        }
        if(verified())return
        if(RouterSetup.versionAtLeast(version,7,19) && !RouterSetup.versionAtLeast(version,7,21)){
            val settings=try{api.setupRead("/certificate/settings")}
                catch(e:RouterUnreachable){throw e}
                catch(e:RouterException){if(e.code==401)throw e else null}
                catch(_:SetupFailure){null}
            if(settings!=null && legacyTrust(version,settings) && retryTrust() && verified())return
        }
        if(roots(api).isNotEmpty())throw SetupFailure(tr("ISRG Root X1 already exists. Check its trust settings and the server chain."))
        if(!approve())throw SetupFailure(tr("Certificate import cancelled."))
        verify(pem)
        val file="aram-x1-"+UUID.randomUUID()+".pem"
        try {
            api.call("PUT","/file",JSONObject().put("name",file).put("type","file").put("contents",pem))
            val read=api.readFile(file)?.replace("\r\n","\n")?.trim()
            if(read!=pem.trim())throw SetupFailure(tr("Certificate file verification failed."))
            if(roots(api).isNotEmpty())throw SetupFailure(tr("Certificate list changed. Retry setup."))
            api.call("POST","/certificate/import",JSONObject().put("file-name",file).put("passphrase","").put("trusted","no"))
            val root=roots(api).singleOrNull() ?: throw SetupFailure(tr("Certificate file verification failed."))
            val path="/certificate/"+root.getString(".id")
            if(!root.optBoolean("trusted"))api.call("PATCH",path,JSONObject().put("trusted","yes"))
            try {
                probe(api)
            } catch(e:Exception) {
                withContext(NonCancellable) { api.call("PATCH",path,JSONObject().put("trusted","no")) }
                throw e
            }
        } finally {
            withContext(NonCancellable) {
                val rows=api.objects(api.call("GET","/file?name="+file+"&.proplist=.id,name"))
                rows.singleOrNull { it.optString("name")==file }?.let { api.deleteFile(it.getString(".id")) }
            }
        }
    }
}
