package io.github.cherycontrol

import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.io.File

data class UpdateOffer(val id: Long,val build: Long,val version: String,val notes: String,val artifactID: Long,val size: Long,val sha256: String,val url: String)

data class UpdatePackageIdentity(val name: String,val build: Long,val version: String?,val certificates: Set<String>,val debuggable: Boolean)

/** Android-only policy; reads the project's own GitHub Releases feed, never accepts the iOS artifact tuple. */
object AppUpdateProtocol {
    const val PACKAGE_NAME="cn.wfsever.cherycontrol"
    const val ORIGIN="https://api.github.com"
    const val REPO_OWNER="zhiyu0215"
    const val REPO_NAME="chery-link"
    const val REPO_URL="https://github.com/zhiyu0215/chery-link"
    const val RELEASES_URL="https://github.com/zhiyu0215/chery-link/releases"
    const val APK_ASSET="app-release.apk"
    const val MAX_BYTES=262144000L
    const val MAX_METADATA=262144
    const val RELEASE_CERT="a194cf4ba442dc8ae0e7fd92efc5299539644857e4ba7d59dec01e61fb34c6ee"
    fun checkURL(build: Long): String {
        require(build>0)
        return "$ORIGIN/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    }
    private fun integer(j: JSONObject,key: String): Long {
        val v=j.get(key); require(v is Int || v is Long)
        return (v as Number).toLong()
    }
    private fun positive(j: JSONObject,key: String)=integer(j,key).also { require(it>0) }
    fun decode(bytes: ByteArray,currentBuild: Long): UpdateOffer? {
        require(currentBuild>0 && bytes.isNotEmpty() && bytes.size<=MAX_METADATA)
        val root=JSONObject(String(bytes,Charsets.UTF_8))
        val tag=root.optString("tag_name").trim()
        require(tag.isNotEmpty() && tag.length<=64) {"发布标签缺失"}
        val version=tag.removePrefix("v").removePrefix("V").trim()
        require(Regex("[0-9]+\\.[0-9]+(\\.[0-9]+)?").matches(version)) {"版本标签格式异常"}
        val build=version.split(".").getOrNull(1)?.toLongOrNull() ?: 0L
        require(build>0) {"版本号无法识别"}
        val notes=root.optString("body","").take(20000)
        val assets=root.optJSONArray("assets") ?: error("发布资源缺失")
        var apk: JSONObject?=null
        for(i in 0 until assets.length()) {
            val a=assets.optJSONObject(i) ?: continue
            if(a.optString("name").equals(APK_ASSET,true)) {apk=a;break}
        }
        val artifact=apk ?: return null
        val id=positive(artifact,"id")
        val size=positive(artifact,"size"); require(size<=MAX_BYTES)
        val raw=artifact.optString("browser_download_url")
        val url=downloadURL(raw,id)
        val declared=artifact.optString("digest","")
        val digest=if(declared.startsWith("sha256:")) declared.removePrefix("sha256:").lowercase() else ""
        require(digest.isEmpty() || Regex("[a-f0-9]{64}").matches(digest))
        if(build<=currentBuild) return null
        return UpdateOffer(id,build,version,notes,id,size,digest,url)
    }
    fun downloadURL(raw: String,id: Long): String {
        require(id>0 && raw.length<=1024 && raw.none { it.isWhitespace() || it.isISOControl() })
        val uri=URI(raw)
        require(uri.rawQuery==null && uri.rawFragment==null && uri.rawUserInfo==null)
        require(uri.isAbsolute && uri.scheme=="https" && uri.host=="github.com" && uri.port in listOf(-1,443))
        val path=uri.rawPath
        require(path.endsWith("/$APK_ASSET"))
        require(path.contains("/$REPO_OWNER/$REPO_NAME/releases/download/"))
        return raw
    }
    fun digest(bytes: ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    fun verifyIdentity(installed: UpdatePackageIdentity,candidate: UpdatePackageIdentity,offer: UpdateOffer) {
        if(candidate.name!=installed.name || candidate.name!=PACKAGE_NAME) throw UpdateValidationException(UpdateIssue.PACKAGE)
        if(candidate.build!=offer.build || candidate.build<=installed.build || candidate.version!=offer.version) throw UpdateValidationException(UpdateIssue.VERSION)
        val expected=setOf(RELEASE_CERT)
        if(installed.certificates!=expected) throw UpdateValidationException(UpdateIssue.INSTALLED_SIGNATURE)
        if(candidate.certificates!=expected) throw UpdateValidationException(UpdateIssue.DOWNLOADED_SIGNATURE)
        if(candidate.debuggable) throw UpdateValidationException(UpdateIssue.DEBUG_PACKAGE)
    }
    fun verifyFile(file: File,offer: UpdateOffer) {
        if(file.length()!=offer.size || file.length() !in 1..MAX_BYTES) throw UpdateValidationException(UpdateIssue.SIZE)
        if(offer.sha256.isEmpty()) return
        val digest=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer=ByteArray(65536); while(true) { val n=input.read(buffer); if(n<0) break; digest.update(buffer,0,n) } }
        val actual=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if(actual!=offer.sha256) throw UpdateValidationException(UpdateIssue.HASH)
    }
}
