package io.github.cherycontrol

import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Dedicated anonymous HTTPS requests: no vehicle session and only whitelisted redirects. */
class AppUpdateTransfer(private val open: (String)->HttpsURLConnection = { URL(it).openConnection() as HttpsURLConnection }) {
    private val cancelled=AtomicBoolean(false)
    @Volatile private var connection: HttpsURLConnection?=null
    fun cancel() { cancelled.set(true); connection?.disconnect() }
    private fun active() { if(cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException() }
    private class NotFound: Exception()
    private companion object {
        const val AGENT="chery-link-android"
        val HOSTS=setOf("api.github.com","github.com","objects.githubusercontent.com","release-assets.githubusercontent.com")
    }
    /** Single request, no automatic redirects: each hop is validated against the whitelist. */
    private fun <T> get(url: String,timeout: Int,work: (HttpsURLConnection)->T): T {
        active()
        val id=UUID.randomUUID().toString()
        var current=url
        var hops=0
        while(true) {
            active()
            val start=System.nanoTime()
            DiagnosticLog.current?.record("update.request",JSONObject().put("id",id).put("method","GET").put("url",current))
            val conn=open(current)
            connection=conn
            try {
                conn.instanceFollowRedirects=false; conn.useCaches=false
                conn.connectTimeout=15000; conn.readTimeout=timeout
                conn.setRequestProperty("User-Agent",AGENT)
                conn.setRequestProperty("Accept","application/vnd.github+json, application/json, application/vnd.android.package-archive")
                conn.setRequestProperty("Accept-Encoding","identity")
                val code=conn.responseCode
                DiagnosticLog.current?.record("update.response",JSONObject().put("id",id).put("status",code)
                    .put("duration_ms",(System.nanoTime()-start)/1000000))
                if(code in 301..308) {
                    val location=conn.getHeaderField("Location") ?: throw UpdateValidationException(UpdateIssue.HTTP)
                    require(hops<5) {"重定向次数过多"}
                    val next=URI(current).resolve(location)
                    require(next.isAbsolute && next.scheme=="https" && next.host in HOSTS) {"重定向目标不受信任"}
                    hops++; current=next.toString(); continue
                }
                if(code==404) throw NotFound()
                if(code!=200) throw UpdateValidationException(UpdateIssue.HTTP)
                if(conn.contentEncoding!=null && !conn.contentEncoding.equals("identity",true)) throw UpdateValidationException(UpdateIssue.ENCODING)
                return work(conn)
            } catch(e: Exception) {
                if(cancelled.get()) throw CancellationException()
                if(e !is NotFound) DiagnosticLog.current?.record("update.error",JSONObject().put("id",id).put("kind",e.javaClass.simpleName).put("duration_ms",(System.nanoTime()-start)/1000000))
                throw e
            } finally { conn.disconnect(); connection=null }
        }
    }
    fun check(build: Long): UpdateOffer? = try {
        get(AppUpdateProtocol.checkURL(build),15000) { c ->
            require(c.contentLengthLong<=AppUpdateProtocol.MAX_METADATA)
            val out=ByteArrayOutputStream()
            c.inputStream.use { input -> val buffer=ByteArray(8192); while(true) {
                active(); val n=input.read(buffer); if(n<0) break
                require(out.size()+n<=AppUpdateProtocol.MAX_METADATA); out.write(buffer,0,n)
            } }
            DiagnosticLog.current?.record("update.metadata",JSONObject().put("bytes",out.size()))
            active(); AppUpdateProtocol.decode(out.toByteArray(),build)
        }
    } catch(_: NotFound) { null }
    fun download(offer: UpdateOffer,destination: File,progress: (Long)->Unit) {
        require(offer.url==AppUpdateProtocol.downloadURL(offer.url,offer.artifactID))
        try {
            get(offer.url,30000) { c ->
                if(c.contentLengthLong!=-1L && c.contentLengthLong!=offer.size) throw UpdateValidationException(UpdateIssue.SIZE)
                var total=0L
                val deadline=System.nanoTime()+120000000000L
                c.inputStream.use { input -> destination.outputStream().use { output ->
                    val buffer=ByteArray(65536)
                    while(true) {
                        active(); if(System.nanoTime()>=deadline) throw UpdateValidationException(UpdateIssue.TIMEOUT)
                        val n=input.read(buffer); if(n<0) break
                        total+=n; if(total>offer.size || total>AppUpdateProtocol.MAX_BYTES) throw UpdateValidationException(UpdateIssue.SIZE)
                        output.write(buffer,0,n); progress(total)
                    }
                } }
                active(); AppUpdateProtocol.verifyFile(destination,offer)
                DiagnosticLog.current?.record("update.download_verified",JSONObject().put("bytes",destination.length()).put("artifact_id",offer.artifactID))
            }
        } catch(e: Exception) { destination.delete(); throw e }
    }
}
