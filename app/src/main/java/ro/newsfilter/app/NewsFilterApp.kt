package ro.newsfilter.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import dagger.hilt.android.HiltAndroidApp
import okhttp3.OkHttpClient
import ro.newsfilter.app.core.auth.SessionManager
import ro.newsfilter.app.worker.NewsSyncScheduler
import javax.inject.Inject

/**
 * Application class cu @HiltAndroidApp — punct de intrare pentru Hilt DI.
 *
 * Decizie tehnică: Implementăm Configuration.Provider pentru a injecta
 * HiltWorkerFactory în WorkManager. Asta permite ca WorkManager-ul să
 * creeze Worker-i cu dependențe Hilt (@HiltWorker).
 *
 * Creăm și canalul de notificări la pornirea aplicației (necesar pe API 26+).
 */
@HiltAndroidApp
class NewsFilterApp : Application(), Configuration.Provider, ImageLoaderFactory {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var sessionManager: SessionManager

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    /**
     * ImageLoader-ul Coil folosit de toată aplicația. Unele CDN-uri ale editorilor (Cloudflare,
     * protecție hotlink) resping User-Agent-ul implicit „okhttp/…”, așa că ne prezentăm ca un
     * browser mobil. `Referer`-ul (pagina articolului) se adaugă per cerere în `ArticleImage`.
     */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient {
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    chain.proceed(
                        request.newBuilder()
                            .header("User-Agent", IMAGE_USER_AGENT)
                            .apply { if (request.header("Accept") == null) header("Accept", IMAGE_ACCEPT) }
                            .build()
                    )
                }
                .build()
        }
        .build()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Oglindește starea Firebase Auth în DataStore (deconectare automată dacă sesiunea dispare).
        sessionManager.start()
        // Sincronizare periodică în fundal (offline-first); workerul nu face nimic fără sesiune.
        NewsSyncScheduler.schedulePeriodicSync(this)
    }

    private fun createNotificationChannel() {
        val notificationManager = getSystemService(NotificationManager::class.java)

        val dailyChannel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.channel_name_news),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.channel_desc_news)
        }
        notificationManager.createNotificationChannel(dailyChannel)

        val marketChannel = NotificationChannel(
            MARKET_CHANNEL_ID,
            getString(R.string.channel_name_market),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.channel_desc_market)
        }
        notificationManager.createNotificationChannel(marketChannel)

        val audioChannel = NotificationChannel(
            AUDIO_CHANNEL_ID,
            getString(R.string.channel_name_audio),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_desc_audio)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(audioChannel)
    }

    companion object {
        private const val IMAGE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        private const val IMAGE_ACCEPT = "image/webp,image/*;q=0.8"

        const val NOTIFICATION_CHANNEL_ID = "daily_news_channel"
        const val AUDIO_CHANNEL_ID = "audio_playback_channel"
        const val MARKET_CHANNEL_ID = "market_alerts_channel"
    }
}

