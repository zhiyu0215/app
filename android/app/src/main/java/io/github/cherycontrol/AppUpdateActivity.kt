package io.github.cherycontrol

import android.app.Activity
import android.os.Bundle
import android.content.Intent
import android.content.ClipData
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import android.view.WindowInsets
import android.widget.*
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CancellationException

class AppUpdateActivity: Activity() {
    private val executor=Executors.newSingleThreadExecutor()
    private var transfer: AppUpdateTransfer?=null
    private var offer: UpdateOffer?=null
    private var working=false
    private var status=""
    private var verified: File?=null
    private var handedToInstaller=false
    private lateinit var directory: File
    private lateinit var statusView: TextView
    private lateinit var progress: ProgressBar
    private val mint=Color.rgb(124,232,198)
    private fun dp(n: Int)=(n*resources.displayMetrics.density).toInt()
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val base=File(cacheDir,"app-updates").apply { mkdirs() }
        // Files handed to the external installer survive page closure; clean old copies later.
        base.listFiles()?.filter { System.currentTimeMillis()-it.lastModified()>7*86400000L }?.forEach { it.deleteRecursively() }
        directory=File(base,UUID.randomUUID().toString()).apply { mkdirs() }
        render(); check()
    }
    private fun render() {
        val ui=UiKit(this)
        val layout=ui.column().apply {setPadding(dp(20),dp(16),dp(20),dp(28))}
        val scroll=ScrollView(this).apply {setBackgroundColor(ui.bg);addView(layout)}
        setContentView(scroll);ui.fitSystemBars(this,scroll)
        val header=ui.row();header.addView(ui.iconButton(R.drawable.ic_back,"返回") {finish()});ui.gap(header,14);header.addView(ui.text("版本与更新",23f,ui.white,true));layout.addView(header);ui.space(layout,26)
        val installed=packageManager.getPackageInfo(packageName,0)
        val current=ui.panel(20)
        ui.label(current,"当前版本",12f,ui.secondary);ui.space(current,10);ui.label(current,installed.versionName ?: "未知",32f,ui.white,true);ui.space(current,8)
        ui.label(current,"构建 ${ApkUpdateVerifier.build(installed)} · 安卓稳定版",12f,ui.secondary);layout.addView(current);ui.space(layout,16)
        val notes=ui.panel(18)
        ui.label(notes,"本次更新内容 · ${installed.versionName}",17f,ui.white,true);ui.space(notes,12)
        val bundledNotes=runCatching {assets.open("release-notes-${installed.versionName}.txt").bufferedReader().use {it.readText()}}.getOrDefault("本版本暂无内置更新说明，完整更新重点请查看发布页。")
        ui.label(notes,bundledNotes,14f,ui.secondary);layout.addView(notes);ui.space(layout,16)
        val repo=ui.panel(18)
        ui.label(repo,"开源仓库",12f,ui.secondary);ui.space(repo,8)
        val repoLink=ui.text(AppUpdateProtocol.REPO_URL,13f,ui.mint,true)
        ui.interactive(repoLink) {runCatching {startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(AppUpdateProtocol.REPO_URL)))}}
        repo.addView(repoLink);ui.space(repo,12);ui.line(repo);ui.space(repo,12)
        val releasesLink=ui.text("查看全部版本与更新重点",13f,ui.mint,true)
        ui.interactive(releasesLink) {runCatching {startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(AppUpdateProtocol.RELEASES_URL)))}}
        repo.addView(releasesLink);layout.addView(repo);ui.space(layout,20)
        statusView=ui.text(status,14f,ui.mint).also {layout.addView(it)};ui.space(layout,12)
        progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {max=100;isIndeterminate=working && offer==null;visibility=if(working) android.view.View.VISIBLE else android.view.View.GONE;progressTintList=android.content.res.ColorStateList.valueOf(ui.mint)}
        layout.addView(progress)
        offer?.let {update ->
            ui.space(layout,10);val notes=ui.panel(20)
            ui.label(notes,"新版本 ${update.version}",22f,ui.white,true);ui.space(notes,8);ui.label(notes,"构建 ${update.build} · %.1f MiB".format(update.size/1048576.0),12f,ui.secondary)
            ui.space(notes,18);ui.line(notes);ui.space(notes,18);ui.label(notes,update.notes.ifBlank {"暂无更新说明"},14f,ui.secondary);layout.addView(notes)
        }
        ui.space(layout,24)
        if(offer!=null && verified==null) {layout.addView(ui.action("下载并校验",true,!working) {download()});ui.space(layout,10)}
        if(verified!=null) {layout.addView(ui.action("安装更新",true,!working) {install()});ui.space(layout,10)}
        layout.addView(ui.action("检查更新",offer==null,!working) {check()})
        if(working) {ui.space(layout,10);layout.addView(ui.action("取消") {transfer?.cancel();status="正在取消…";statusView.text=status})}
        ui.space(layout,22);ui.label(layout,"仅下载安卓 APK，校验文件、包名、版本和原发布证书后交由系统确认安装。",12f,ui.secondary)
    }
    private fun job(stage: UpdateStage,work: (AppUpdateTransfer)->Unit) {
        if(working) return
        val task=AppUpdateTransfer(); transfer=task; working=true; render()
        executor.execute {
            var failure: Exception?=null
            try { work(task) } catch(e: Exception) { failure=e }
            runOnUiThread {
                if(isDestroyed || isFinishing) return@runOnUiThread
                transfer=null; working=false
                if(failure!=null) {
                    status=UpdateFeedback.message(failure,stage)
                    DiagnosticLog.current?.record("update.validation_failure",org.json.JSONObject().put("stage",stage.name).put("issue",(failure as? UpdateValidationException)?.issue?.name ?: failure.javaClass.simpleName))
                    if(stage==UpdateStage.INSTALL) {verified?.delete();verified=null}
                    File(directory,"download.part").delete()
                }
                render()
            }
        }
    }
    private fun check() {
        if(working) return
        verified?.delete(); verified=null; offer=null; working=true; status="正在检查更新…"; render()
        // 走 UpdateDiscovery 的共享检查：失败原因会保留，首页横幅与「我的」行同步刷新
        UpdateDiscovery.retry(applicationContext) {
            if(isDestroyed || isFinishing) return@retry
            working=false
            offer=UpdateDiscovery.offer
            status=if(offer!=null) "发现新版本，可查看说明后下载" else UpdateDiscovery.lastFailure ?: "当前已是最新版本"
            render()
        }
    }
    private fun download() {
        val selected=offer ?: return
        status="正在下载…"
        job(UpdateStage.DOWNLOAD) { transfer ->
            val partial=File(directory,"download.part")
            try {
                var last=0L
                transfer.download(selected,partial) { received ->
                    val now=System.nanoTime()
                    if(now-last>100000000L || received==selected.size) {
                        last=now
                        runOnUiThread { if(!isDestroyed && !isFinishing) {
                            progress.isIndeterminate=false; progress.progress=(received*100/selected.size).toInt()
                            statusView.text="正在下载 ${received*100/selected.size}%"
                        } }
                    }
                }
                ApkUpdateVerifier.verify(this,partial,selected)
                val destination=File(directory,"verified.apk")
                require(partial.renameTo(destination))
                verified=destination; status="校验通过，可安装更新"
            } catch(e: Exception) { partial.delete(); throw e }
        }
    }
    private fun install() {
        val file=verified ?: return; val selected=offer ?: return
        if(!packageManager.canRequestPackageInstalls()) {
            try { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:$packageName")))
                status="请允许安装本应用提供的更新，返回后点击「安装更新」。"; render()
            } catch(_: android.content.ActivityNotFoundException) { status="请在系统设置中允许此应用安装更新。"; render() }
            return
        }
        status="正在复核安装包…"
        job(UpdateStage.INSTALL) {
            ApkUpdateVerifier.verify(this,file,selected)
            runOnUiThread {
                if(isDestroyed || isFinishing) return@runOnUiThread
                val uri=Uri.parse("content://$packageName.updates/${directory.name}/verified.apk")
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri,"application/vnd.android.package-archive")
                        clipData=ClipData.newRawUri("更新安装包",uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                    handedToInstaller=true; status="已交给系统安装器，请确认安装。"
                } catch(_: android.content.ActivityNotFoundException) { status="未找到系统安装器。" }
            }
        }
    }
    override fun onStop() { transfer?.cancel(); super.onStop() }
    override fun onDestroy() {
        transfer?.cancel()
        if(!handedToInstaller && ::directory.isInitialized) executor.execute { directory.deleteRecursively() }
        executor.shutdown()
        super.onDestroy()
    }
}
