package dev.sparsecheckout.git

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.Alarm
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Project-level coordinator that watches Git repository changes (branch switch, pull, multi-root
 * changes) and external edits to `.git/info/sparse-checkout` or `.git/config`, debouncing refresh
 * notifications to UI panels.
 */
@Service(Service.Level.PROJECT)
class SparseCheckoutProjectService(private val project: Project) : Disposable {

    companion object {
        const val NOTIFICATION_GROUP_ID = "Git Sparse Checkout"
        private const val REFRESH_DEBOUNCE_MS = 250

        fun getInstance(project: Project): SparseCheckoutProjectService = project.service()
    }

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val debounceAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    init {
        val connection = project.messageBus.connect(this)

        connection.subscribe(
            GitRepository.GIT_REPO_CHANGE,
            GitRepositoryChangeListener {
                scheduleNotifyListeners()
            }
        )

        connection.subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    val relevant = events.any { event ->
                        val p = event.path.replace('\\', '/')
                        p.endsWith("/info/sparse-checkout") ||
                            p.endsWith("/.git/config") ||
                            p.endsWith("/.git/HEAD")
                    }
                    if (relevant) {
                        scheduleNotifyListeners()
                    }
                }
            }
        )
    }

    fun addChangeListener(disposable: Disposable, listener: () -> Unit) {
        listeners.add(listener)
        com.intellij.openapi.util.Disposer.register(disposable) {
            listeners.remove(listener)
        }
    }

    fun getGitRepositories(): List<GitRepository> {
        return GitRepositoryManager.getInstance(project).repositories
            .sortedBy { it.root.path }
    }

    fun refreshAfterSparseCheckout(repoRoot: Path) {
        val vf: VirtualFile? = VirtualFileManager.getInstance().refreshAndFindFileByNioPath(repoRoot)
        if (vf != null) {
            VfsUtil.markDirtyAndRefresh(true, true, true, vf)
        }
        val repo = getGitRepositories().firstOrNull { it.root.toNioPath() == repoRoot }
        repo?.update()
        scheduleNotifyListeners()
    }

    fun notifyInfo(title: String, content: String) {
        notify(title, content, NotificationType.INFORMATION)
    }

    fun notifyWarning(title: String, content: String) {
        notify(title, content, NotificationType.WARNING)
    }

    fun notifyError(title: String, content: String) {
        notify(title, content, NotificationType.ERROR)
    }

    private fun notify(title: String, content: String, type: NotificationType) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(title, content, type)
            .notify(project)
    }

    private fun scheduleNotifyListeners() {
        debounceAlarm.cancelAllRequests()
        debounceAlarm.addRequest(
            {
                if (project.isDisposed) return@addRequest
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) {
                        listeners.forEach { it() }
                    }
                }
            },
            REFRESH_DEBOUNCE_MS,
        )
    }

    override fun dispose() {
        listeners.clear()
    }
}
