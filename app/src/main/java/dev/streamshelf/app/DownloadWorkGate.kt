package dev.streamshelf.app

/**
 * Prevent deletion of download work-in-progress. Both operations must acquire
 * this gate, so a new download cannot start between cleanup confirmation and
 * cleanup completion. A killed app resets the gate automatically.
 */
object DownloadWorkGate {
    private var downloading = false
    private var cleaning = false

    @Synchronized fun beginDownload(): Boolean {
        if (downloading || cleaning) return false
        downloading = true
        return true
    }

    @Synchronized fun endDownload() {
        downloading = false
    }

    @Synchronized fun beginCleanup(): Boolean {
        if (downloading || cleaning) return false
        cleaning = true
        return true
    }

    @Synchronized fun endCleanup() {
        cleaning = false
    }

    @Synchronized fun isDownloading(): Boolean = downloading
    @Synchronized fun isCleaning(): Boolean = cleaning
    @Synchronized fun isBusy(): Boolean = downloading || cleaning
}
