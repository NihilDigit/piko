package dev.piko.download

import dev.piko.shared.i18n.tr

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.snapshotFlow
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.piko.MainActivity
import dev.piko.ui.PikoServices
import dev.piko.ui.WorkNotice
import dev.piko.ui.backgroundWorkChanges
import dev.piko.ui.hasBackgroundWork
import dev.piko.ui.fileWorkChanges
import dev.piko.ui.workNotices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * 后台工作的系统通知，只在应用不在前台时出现（[AppVisibility]）：前台时传输页的行、网盘页的 sheet 与 Snackbar 已经说明了。
 *
 * 进度：应用退到后台而还有工作在跑时拉起前台服务，它挂着那条进度通知；回到前台时服务自己退下、撤掉通知，见 [PikoDownloadService]。
 * 前台服务必须挂着一条通知，所以「前台不显示进度通知」只能做成「前台不开前台服务」：应用在前台时进程本就是前台优先级，
 * 用不着它。
 *
 * 结局（下载完成、归档完成等，汇总见 workNotices）：不在前台时发一条，渠道与进度分开，进度不出声，结局要能提醒到人。
 * 前台时不发，由页内的提示说明。
 */
internal class WorkResultNotifier(
    private val app: Application,
    private val services: PikoServices,
    private val scope: CoroutineScope,
) {
    private var nextNotificationId = FIRST_NOTIFICATION_ID

    fun start() {
        createChannel()
        scope.launch {
            AppVisibility.visible.collect { visible ->
                if (!visible) {
                    services.driveWorkspace.flushPersistence()
                    services.downloadManager.flushPersistence()
                    services.uploadManager.flushPersistence()
                } else {
                    // 等待冷启动任务表完成恢复，再判断暂停状态。
                    services.downloadManager.flushPersistence()
                    services.uploadManager.flushPersistence()
                    services.onAppForegrounded()
                    val (downloads, uploads) = PikoDownloadService.consumeTimedOutTransfers()
                    downloads.forEach { id ->
                        if (services.downloadManager.tasks.value[id]?.status == DownloadStatus.PAUSED) services.downloadManager.startDownload(id)
                    }
                    uploads.forEach { id ->
                        if (services.uploadManager.tasks.value[id]?.status == dev.piko.shared.upload.UploadStatus.PAUSED) services.uploadManager.resume(id)
                    }
                }
            }
        }
        // workNotices 与下面的判断都读 Compose 状态，在主线程上收
        scope.launch(Dispatchers.Main) {
            services.workNotices().collect { notice -> if (!AppVisibility.isVisible) post(notice) }
        }
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch(Dispatchers.Main) {
            // 下载与上传的任务表是 StateFlow，snapshotFlow 看不到它们的变化，另外合进来；
            // 前台可见时不订阅高频任务流，避免每 200~500ms 无谓唤醒主线程，仅在退到后台期间挂载观察。
            val busy = combine(
                services.backgroundWorkChanges(),
                services.downloadManager.tasks,
                services.uploadManager.tasks,
                services.fileWorkChanges(),
                dev.piko.shared.media.proxy.ExternalPlayerStreams.active,
            ) { _, _, _, _, _ -> services.hasBackgroundWork() }
            AppVisibility.visible
                .flatMapLatest { visible -> if (visible) flowOf(false) else busy }
                .distinctUntilChanged()
                .collect { needed -> if (needed) PikoDownloadService.start(app) }
        }
    }

    private fun post(notice: WorkNotice) {
        val manager = NotificationManagerCompat.from(app)
        // Android 13 起要用户授予通知权限；没给就不发，不去弹权限框打断
        if (!manager.areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(
            app,
            0,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(notice.title)
            .setContentText(notice.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.message))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(nextNotificationId++, notification) }
    }

    fun refreshChannel() {
        createChannel()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, tr("任务结果", "Task results", "タスクの結果", "작업 결과", "任務結果"), NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = tr("下载、上传、解压、归档与查找重复完成或失败时提醒", "Notify when downloads, uploads, extraction, archiving or duplicate searches finish or fail", "ダウンロード・アップロード・解凍・アーカイブ・重複検索の完了や失敗を通知", "다운로드, 업로드, 압축 해제, 보관 또는 중복 검색의 완료 및 실패 알림", "下載、上傳、解壓縮、歸檔與尋找重複檔案完成或失敗時通知")
        }
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        fun postTimeout(app: Application) {
            val notifier = WorkResultNotifier(app, dev.piko.PikoApplication.instance.services, dev.piko.PikoApplication.instance.appScope)
            notifier.createChannel()
            notifier.post(WorkNotice(
                tr("后台传输已暂停", "Background transfers paused", "バックグラウンド転送を一時停止しました", "백그라운드 전송 일시 중지", "背景傳輸已暫停"),
                tr("已达系统单次后台时长上限，打开 Piko 将自动继续。", "The system background time limit was reached. Open Piko to resume automatically.", "システムのバックグラウンド実行時間の上限に達しました。Piko を開くと自動的に再開します。", "시스템 백그라운드 실행 시간 한도에 도달했습니다. Piko를 열면 자동으로 계속됩니다.", "已達系統單次背景時長上限，開啟 Piko 將自動繼續。"),
            ))
        }

        private const val CHANNEL_ID = "piko_work_results"
        // 与传输进度的常驻通知（9527）错开
        private const val FIRST_NOTIFICATION_ID = 20_000
    }
}
