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
import dev.sparsecheckout.model.ConeSelectionEngine
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager
import java.nio.file.Files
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
        private const val MAX_TARGETED_VFS_PATHS = 32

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

    fun refreshAfterSparseCheckout(
        repoRoot: Path,
        addedPaths: Collection<String> = emptyList(),
        removedPaths: Collection<String> = emptyList(),
        notifyListeners: Boolean = true,
    ) {
        refreshAffectedVfs(repoRoot, addedPaths, removedPaths)

        // Update Git4Idea repository state asynchronously so we never block the user's progress task.
        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val repo = getGitRepositories().firstOrNull { it.root.toNioPath() == repoRoot }
            repo?.update()
        }

        if (notifyListeners) {
            scheduleNotifyListeners()
        }
    }

    private fun refreshAffectedVfs(
        repoRoot: Path,
        addedPaths: Collection<String>,
        removedPaths: Collection<String>,
    ) {
        val vfm = VirtualFileManager.getInstance()
        val added = ConeSelectionEngine.normalize(addedPaths.toSet())
        val removed = ConeSelectionEngine.normalize(removedPaths.toSet())

        if ((added.isEmpty() && removed.isEmpty()) || (added.size + removed.size > MAX_TARGETED_VFS_PATHS)) {
            val vf: VirtualFile? = vfm.refreshAndFindFileByNioPath(repoRoot)
            if (vf != null) {
                VfsUtil.markDirtyAndRefresh(true, true, true, vf)
            }
            return
        }

        val recursiveTargets = LinkedHashSet<VirtualFile>()
        val shallowTargets = LinkedHashSet<VirtualFile>()
        vfm.findFileByNioPath(repoRoot)?.let { shallowTargets.add(it) }

        for (rel in added) {
            val abs = repoRoot.resolve(rel)
            val targetVf = vfm.refreshAndFindFileByNioPath(abs)
            if (targetVf != null) {
                recursiveTargets.add(targetVf)
            }
            abs.parent?.let { vfm.findFileByNioPath(it) }?.let { shallowTargets.add(it) }
        }

        for (rel in removed) {
            val abs = repoRoot.resolve(rel)
            vfm.findFileByNioPath(abs)?.let { recursiveTargets.add(it) }
            var parent = abs.parent
            while (parent != null && parent.startsWith(repoRoot) && parent != repoRoot) {
                vfm.findFileByNioPath(parent)?.let { shallowTargets.add(it) }
                if (Files.exists(parent)) break
                parent = parent.parent
            }
        }

        if (shallowTargets.isNotEmpty()) {
            VfsUtil.markDirtyAndRefresh(true, false, true, *shallowTargets.toTypedArray())
        }
        if (recursiveTargets.isNotEmpty()) {
            VfsUtil.markDirtyAndRefresh(true, true, true, *recursiveTargets.toTypedArray())
        }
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
