package dev.appstore.client

import android.app.Application
import android.net.http.HttpResponseCache
import java.io.File

class AppStoreApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // A small disk cache for the store list and logos. With the store's ETags, an unchanged list costs
        // a tiny 304 instead of a full download, and logos are reused for 30 days. APKs never go in here.
        runCatching { HttpResponseCache.install(File(cacheDir, "http"), 10L * 1024 * 1024) }
    }
}
