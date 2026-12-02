package ro.newsfilter.app.data.repository

import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import com.google.android.gms.tasks.Task
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import ro.newsfilter.app.data.local.AppDatabase
import ro.newsfilter.app.core.auth.SessionManager
import ro.newsfilter.app.core.network.UserFacingException
import ro.newsfilter.app.core.util.NetworkMonitor
import ro.newsfilter.app.data.local.dao.NewsDao
import ro.newsfilter.app.data.local.entity.toDomain
import ro.newsfilter.app.data.local.entity.toEntity
import ro.newsfilter.app.data.preferences.UserPreferencesRepository
import ro.newsfilter.app.data.remote.firestore.FirestorePaths
import ro.newsfilter.app.data.remote.firestore.toBookmarkData
import ro.newsfilter.app.data.remote.firestore.toNewsArticleOrNull
import ro.newsfilter.app.data.remote.localnews.BingNewsRssSource
import ro.newsfilter.app.data.remote.localnews.GoogleNewsRssSource
import ro.newsfilter.app.data.remote.localnews.LocalNewsAiEnricher
import ro.newsfilter.app.domain.model.Category
import ro.newsfilter.app.domain.model.NewsArticle
import ro.newsfilter.app.domain.model.READ_GRACE_PERIOD_MS
import ro.newsfilter.app.domain.repository.NewsRepository
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Implementarea [NewsRepository] — punctul în care se întâlnesc stocarea **cloud**
 * (Cloud Firestore) și stocarea **locală** (Room).
 *
 * Flux de date (offline-first):
 * ```
 * UI ◄── Flow ── Room (sursa unică de adevăr) ◄── syncFeed() ◄── Firestore `articles`
 *  │                                                   ▲             (scrise de jobul sync/)
 *  └── acțiuni (citit / salvat / vot) ──► Room ──► users/{uid}/bookmarks, users/{uid}/votes
 *                                                   (+ contoarele upvotes / downvotes din articles/{id})
 * ```
 * - Aplicația pornește instantaneu din cache; sincronizarea rulează în fundal
 *   (la deschidere, pull-to-refresh, periodic prin `NewsSyncWorker`).
 * - Sincronizarea este **incrementală** (doar documentele cu `updatedAt` mai nou decât ultima
 *   sincronizare), ca numărul de citiri să rămână mic (planul gratuit: 50.000 / zi).
 * - Starea personală (citit, vot) trăiește în Room; favoritele și voturile sunt și în Firestore,
 *   ca să revină după reautentificare / pe alt dispozitiv.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class NewsRepositoryImpl @Inject constructor(
    private val firestore: FirebaseFirestore,
    private val sessionManager: SessionManager,
    private val preferences: UserPreferencesRepository,
    private val newsDao: NewsDao,
    private val database: AppDatabase,
    private val networkMonitor: NetworkMonitor,
    private val bingNewsSource: BingNewsRssSource,
    private val googleNewsSource: GoogleNewsRssSource,
    private val localNewsEnricher: LocalNewsAiEnricher
) : NewsRepository {

    /** Voturile rapide (ex. 👍 apoi 👎) se trimit pe rând: fiecare tranziție pornește de la cea anterioară. */
    private val voteMutex = Mutex()

    /**
     * Room re-emite doar la modificarea tabelei, nu și la trecerea timpului; de aceea limita
     * perioadei de grație se recalculează la fiecare minut, iar articolele citite expirate
     * dispar singure din feed.
     */
    override fun observeFeed(categories: List<String>, query: String): Flow<List<NewsArticle>> =
        flow {
            while (true) {
                emit(System.currentTimeMillis() - READ_GRACE_PERIOD_MS)
                delay(READ_CUTOFF_TICK_MS)
            }
        }
            .flatMapLatest { cutoff -> newsDao.observeFeed(categories, query, FEED_LIMIT, cutoff) }
            .distinctUntilChanged()
            .map { list -> list.map { it.toDomain() } }

    /**
     * Știrile locale vin direct de pe dispozitiv, nu din Firestore: Bing News RSS (linkuri reale către
     * editori → text complet), cu Google News RSS ca rezervă dacă Bing eșuează sau nu are rezultate.
     * Știrile locale care nu mai apar în rezultat (alt oraș / mai vechi) și nu sunt salvate se
     * șterg, ca feed-ul „📍” să arate doar locația curentă; starea locală (citit, salvat) a
     * celorlalte se păstrează. O eroare de rețea nu șterge nimic (cache-ul rămâne pentru offline).
     *
     * Smart Digest local: articolele noi apar imediat (din RSS), apoi cele mai recente
     * [MAX_LOCAL_ENRICH_PER_SYNC] neprocesate primesc text complet + rezumat ([LocalNewsAiEnricher]),
     * iar celelalte fără imagine primesc doar imaginea editorului (pas fără AI).
     * Câmpurile îmbogățite rămân în Room; un articol a cărui pagină nu s-a putut citi se reîncearcă.
     */
    override suspend fun syncLocalNews(city: String, country: String) {
        if (city.isBlank() && country.isBlank()) return
        ensureOnline()
        val fetched = fetchLocalArticles(city.trim(), country.trim())
        newsDao.deleteStaleInCategory(Category.LOCAL.slug, fetched.map { it.id })
        val existing = newsDao.getArticlesByIds(fetched.map { it.id }).associateBy { it.id }
        val articles = fetched.map { article ->
            val cached = existing[article.id]?.toDomain()
            when {
                cached == null -> article
                cached.isAiProcessed -> article.withLocalEnrichmentFrom(cached)
                else -> article.withLocalImageFrom(cached)
            }
        }
        val saved = upsertKeepingLocalState(articles, serverBookmarksWin = false)
        Log.d(TAG, "Știri locale ($city, $country): $saved salvate în cache")

        val pending = articles.filter { !it.isAiProcessed }
            .sortedByDescending { it.publishedAt }
            .take(MAX_LOCAL_ENRICH_PER_SYNC)
        val enriched = localNewsEnricher.enrich(pending, city.trim().ifBlank { country.trim() })
        Log.d(TAG, "Știri locale: ${saveLocalIfStillCached(enriched)} rezumate generate")

        // Restul articolelor fără imagine: doar imaginea / descrierea din pagină, fără AI.
        val pendingIds = pending.map { it.id }.toSet()
        val withImages = localNewsEnricher.fetchImages(articles.filter { it.id !in pendingIds && it.imageUrl == null })
        Log.d(TAG, "Știri locale: ${saveLocalIfStillCached(withImages)} imagini găsite")
    }

    /** Între timp locația se poate schimba (articolele vechi șterse): nu le reintroducem. */
    private suspend fun saveLocalIfStillCached(articles: List<NewsArticle>): Int {
        if (articles.isEmpty()) return 0
        val stillCached = newsDao.getArticlesByIds(articles.map { it.id }).map { it.id }.toSet()
        return upsertKeepingLocalState(articles.filter { it.id in stillCached }, serverBookmarksWin = false)
    }

    /**
     * Sincronizează toate categoriile (Room filtrează după [categories] și timpul de lectură),
     * deci schimbarea categoriilor nu cere citiri noi. [maxMinutes] nu influențează cererea.
     */
    override suspend fun syncFeed(categories: List<String>, maxMinutes: Int) {
        ensureOnline()
        val uid = requireUid()
        val articles = firestore.collection(FirestorePaths.ARTICLES)
        // Cursorul (DataStore) poate supraviețui unui cache Room golit (migrare distructivă, curățare,
        // date șterse): fără articole în cache, sincronizarea incrementală n-ar mai aduce nimic.
        val lastSync = preferences.lastFeedSync()
            .takeIf { it == 0L || newsDao.countFeedArticles(Category.LOCAL.slug) > 0 } ?: 0L
        val docs = mutableListOf<DocumentSnapshot>()

        // Source.SERVER: altfel, pe o rețea proastă, Firestore întoarce în tăcere cache-ul din memorie (gol).
        if (lastSync == 0L) {
            // Prima sincronizare (cont nou / după deconectare): doar cele mai recente știri.
            docs += articles.orderBy(UPDATED_AT, Query.Direction.DESCENDING)
                .limit(INITIAL_LIMIT).get(Source.SERVER).await().documents
        } else {
            // Toate articolele unei rulări a jobului au același `updatedAt`, deci paginile următoare
            // continuă de la ultimul document (startAfter departajează după id), nu de la timestamp.
            val newer = articles.whereGreaterThan(UPDATED_AT, lastSync.toTimestamp())
                .orderBy(UPDATED_AT).limit(PAGE_SIZE)
            var last: DocumentSnapshot? = null
            for (page in 0 until MAX_PAGES) {
                val query = last?.let { newer.startAfter(it) } ?: newer
                val batch = query.get(Source.SERVER).await().documents
                docs += batch
                if (batch.size < PAGE_SIZE) break
                last = batch.last()
            }
        }

        // Deconectare în timpul citirii: datele nu mai aparțin sesiunii curente (cache-ul a fost golit).
        if (sessionManager.currentUid != uid) return
        val saved = upsertKeepingLocalState(docs.mapNotNull { it.toNewsArticleOrNull() }, serverBookmarksWin = false)
        // Cursorul avansează doar până la ultima rulare citită complet: dacă ne-am oprit la MAX_PAGES
        // în mijlocul unei rulări, documentele ei rămase vin la sincronizarea următoare (cu „>=” ar fi
        // re-citite toate, cu „>” s-ar pierde), așa că le re-citim prin cursorul rulării precedente.
        val stamps = docs.mapNotNull { it.getTimestamp(UPDATED_AT) }
        val complete = docs.size < MAX_PAGES * PAGE_SIZE
        val newCursor = if (complete) stamps.maxOrNull() else stamps.maxOrNull()?.let { top -> stamps.filter { it < top }.maxOrNull() }
        newCursor?.let { preferences.setLastFeedSync(it.toMicros()) }
        Log.d(TAG, "Sincronizare feed: ${docs.size} documente citite, $saved salvate în cache")
    }

    override suspend fun syncBookmarks() {
        ensureOnline()
        val docs = userCollection(FirestorePaths.BOOKMARKS).get(Source.SERVER).await().documents
        val saved = upsertKeepingLocalState(docs.mapNotNull { it.toNewsArticleOrNull(isBookmarked = true) }, serverBookmarksWin = true)
        Log.d(TAG, "Sincronizare favorite: $saved articole")
    }

    override suspend fun requestDeepDive(articleId: String): String {
        val cached = newsDao.getArticleById(articleId)
        cached?.deepDive?.takeIf { it.isNotBlank() }?.let { return it }
        // Știrile locale nu există în Firestore: aprofundarea vine doar din Gemini, pe dispozitiv.
        if (cached?.category == Category.LOCAL.slug) {
            throw UserFacingException("Aprofundarea nu este disponibilă pentru această știre locală.")
        }
        ensureOnline()
        val doc = firestore.collection(FirestorePaths.ARTICLES).document(articleId).get().await()
        val text = doc.getString("deepDive")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw UserFacingException(
                "Aprofundarea pentru acest articol nu este încă gata. Analiza AI se generează automat — revino în câteva minute."
            )
        newsDao.setDeepDive(articleId, text)
        return text
    }

    /**
     * Votul comunității. Room se actualizează optimist (votul + contoarele); în Firestore votul
     * (`users/{uid}/votes/{id}`) și `FieldValue.increment(±1)` pe `articles/{id}` pleacă într-un
     * singur [com.google.firebase.firestore.WriteBatch], iar regulile verifică tranziția
     * (vot nou / schimbat / retras) față de votul anterior de pe server.
     */
    override suspend fun setVote(articleId: String, isPositive: Boolean?): Boolean = voteMutex.withLock {
        val cached = newsDao.getArticleById(articleId)
        val localBefore = cached?.userVote
        if (localBefore == isPositive) return@withLock true
        newsDao.applyVote(
            articleId, isPositive,
            upDelta = voteDelta(localBefore, isPositive, positive = true),
            downDelta = voteDelta(localBefore, isPositive, positive = false)
        )
        // Știrile locale nu au document în `articles` (regulile ar respinge batch-ul): votul rămâne pe dispozitiv.
        if (cached?.category == Category.LOCAL.slug) return@withLock true
        try {
            ensureOnline()
            val voteRef = userCollection(FirestorePaths.VOTES).document(articleId)
            // Votul anterior de pe server (poate diferi de cel local, ex. după reautentificare):
            // contoarele se corectează față de el, altfel regulile resping batch-ul.
            val serverBefore = voteRef.get(Source.SERVER).await().takeIf { it.exists() }?.getBoolean("positive")
            if (serverBefore == isPositive) return@withLock true

            val counters = mutableMapOf<String, Any>(UPDATED_AT to FieldValue.serverTimestamp())
            voteDelta(serverBefore, isPositive, positive = true).takeIf { it != 0 }
                ?.let { counters[UPVOTES] = FieldValue.increment(it.toLong()) }
            voteDelta(serverBefore, isPositive, positive = false).takeIf { it != 0 }
                ?.let { counters[DOWNVOTES] = FieldValue.increment(it.toLong()) }

            val batch = firestore.batch()
            if (isPositive == null) {
                batch.delete(voteRef)
            } else {
                batch.set(voteRef, mapOf("positive" to isPositive, "votedAt" to FieldValue.serverTimestamp()))
            }
            batch.update(firestore.collection(FirestorePaths.ARTICLES).document(articleId), counters)
            batch.commit().await()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Votul nu a putut fi salvat în Firestore: ${e.message}")
            // Revenim la starea anterioară: contoarele locale nu trebuie să conțină voturi netrimise.
            newsDao.applyVote(
                articleId, localBefore,
                upDelta = voteDelta(isPositive, localBefore, positive = true),
                downDelta = voteDelta(isPositive, localBefore, positive = false)
            )
            false
        }
    }

    override fun observeTrending(query: String): Flow<List<NewsArticle>> {
        val startOfToday = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toString()
        return newsDao.observeTrending(startOfToday, query, FEED_LIMIT).map { list -> list.map { it.toDomain() } }
    }

    override suspend fun markAsRead(articleId: String) {
        newsDao.markAsRead(articleId, System.currentTimeMillis())
    }

    override suspend fun resetReadHistory(): Int = newsDao.resetReadHistory()

    override suspend fun setBookmarked(articleId: String, bookmarked: Boolean): Boolean {
        newsDao.setBookmarked(articleId, bookmarked)
        return try {
            val ref = userCollection(FirestorePaths.BOOKMARKS).document(articleId)
            if (bookmarked) {
                val article = newsDao.getArticleById(articleId)?.toDomain() ?: return false
                awaitWrite { ref.set(article.toBookmarkData()) }
            } else {
                awaitWrite { ref.delete() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Favoritul nu a putut fi sincronizat cu Firestore: ${e.message}")
            false
        }
    }

    override fun getBookmarkedArticles(): Flow<List<NewsArticle>> =
        newsDao.getBookmarkedArticles().map { entities -> entities.map { it.toDomain() } }

    override suspend fun getArticleById(id: String): NewsArticle? =
        newsDao.getArticleById(id)?.toDomain()

    override fun observeArticle(id: String): Flow<NewsArticle?> =
        newsDao.observeArticleById(id).map { it?.toDomain() }.distinctUntilChanged()

    override suspend fun clearOldCache(daysOld: Int) {
        val cutoffTime = System.currentTimeMillis() - (daysOld * 24 * 60 * 60 * 1000L)
        newsDao.clearOldCache(cutoffTime)
    }

    // ------------------------------------------------------------------

    /**
     * Salvează articolele primite păstrând starea locală (citit, vot, analiza descărcată).
     * Favoritele: la feed decide starea locală (acțiunea utilizatorului e mai nouă);
     * la favoritele contului decide Firestore ([serverBookmarksWin]).
     * @return numărul de articole salvate
     */
    private suspend fun upsertKeepingLocalState(articles: List<NewsArticle>, serverBookmarksWin: Boolean): Int {
        if (articles.isEmpty()) return 0
        // Citire + scriere în aceeași tranzacție: un „citit” / „salvat” apăsat în timpul
        // sincronizării nu mai poate fi suprascris cu starea veche.
        return database.withTransaction {
            val existing = newsDao.getArticlesByIds(articles.map { it.id }).associateBy { it.id }
            val entities = articles.map { article ->
                val local = existing[article.id]
                // Copia din favorite e „înghețată” la momentul salvării: dacă local avem deja
                // analiza AI (venită ulterior prin feed), o păstrăm pe cea locală.
                val base = if (serverBookmarksWin && local?.aiSummary != null && article.aiSummary == null) {
                    local.toDomain()
                } else {
                    article
                }
                base.copy(
                    isRead = local?.isRead ?: false,
                    readAt = local?.readAt,
                    isBookmarked = if (serverBookmarksWin || local == null) article.isBookmarked else local.isBookmarked,
                    userVote = local?.userVote,
                    deepDive = base.deepDive ?: local?.deepDive,
                    // Copiile din favorite nu au contoare: păstrăm valorile venite din `articles`.
                    upvotes = if (serverBookmarksWin) local?.upvotes ?: 0 else article.upvotes,
                    downvotes = if (serverBookmarksWin) local?.downvotes ?: 0 else article.downvotes
                ).toEntity()
            }
            newsDao.insertAll(entities)
            entities.size
        }
    }

    /**
     * Așteaptă confirmarea unei scrieri Firestore, cu limită de timp: offline, `await()` nu se
     * termină niciodată. @return false dacă dispozitivul e offline sau serverul nu a confirmat
     * (scrierea rămâne în coada Firestore și pleacă la revenirea rețelei, cât timp aplicația rulează).
     */
    private suspend fun awaitWrite(write: () -> Task<Void>): Boolean {
        if (!networkMonitor.isCurrentlyOnline()) {
            write()
            return false
        }
        return withTimeoutOrNull(WRITE_TIMEOUT_MS) { write().await(); true } ?: false
    }

    private suspend fun fetchLocalArticles(city: String, country: String): List<NewsArticle> {
        val bing = try {
            bingNewsSource.fetch(city, country)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Bing News indisponibil, folosesc Google News: ${e.message}")
            emptyList()
        }
        return bing.ifEmpty { googleNewsSource.fetch(city, country) }
    }

    /** Păstrează conținutul generat anterior pe dispozitiv (RSS-ul aduce din nou doar titlul și linkul). */
    private fun NewsArticle.withLocalEnrichmentFrom(cached: NewsArticle) = copy(
        articleUrl = cached.articleUrl,
        // Imaginea editorului (og:image, salvată la îmbogățire) are prioritate față de miniatura din RSS.
        imageUrl = cached.imageUrl ?: imageUrl,
        summary = cached.summary,
        readTimeMinutes = cached.readTimeMinutes,
        fullContent = cached.fullContent,
        aiSummary = cached.aiSummary,
        aiBullets = cached.aiBullets,
        aiTags = cached.aiTags,
        deepDive = cached.deepDive
    )

    /** Articol încă neprocesat: păstrăm doar ce a găsit pasul de imagini (altfel RSS-ul l-ar șterge). */
    private fun NewsArticle.withLocalImageFrom(cached: NewsArticle) = copy(
        articleUrl = cached.articleUrl,
        imageUrl = cached.imageUrl ?: imageUrl,
        summary = cached.summary.takeIf { it.length > summary.length } ?: summary
    )

    private fun requireUid(): String =
        sessionManager.currentUid ?: throw UserFacingException("Sesiunea a expirat. Autentifică-te din nou.")

    private fun userCollection(name: String) =
        firestore.collection(FirestorePaths.USERS).document(requireUid()).collection(name)

    /** Evită așteptarea timeout-ului când dispozitivul e clar offline. */
    private fun ensureOnline() {
        if (!networkMonitor.isCurrentlyOnline()) throw IOException("Dispozitivul este offline")
    }

    private companion object {
        const val TAG = "NewsFilter"
        const val FEED_LIMIT = 50
        const val READ_CUTOFF_TICK_MS = 60_000L
        const val UPDATED_AT = "updatedAt"
        const val UPVOTES = "upvotes"
        const val DOWNVOTES = "downvotes"
        const val INITIAL_LIMIT = 200L
        const val PAGE_SIZE = 200L
        const val MAX_PAGES = 3
        const val WRITE_TIMEOUT_MS = 10_000L
        /** Câte știri locale noi se rezumă per sincronizare (cota gratuită Gemini: ~3 cereri / sincronizare). */
        const val MAX_LOCAL_ENRICH_PER_SYNC = 12

        /** Variația contorului (upvotes dacă [positive], altfel downvotes) la trecerea [before] → [after]. */
        fun voteDelta(before: Boolean?, after: Boolean?, positive: Boolean): Int =
            (if (after == positive) 1 else 0) - (if (before == positive) 1 else 0)

        /** Timestamp-urile Firestore au precizie de microsecunde: le păstrăm exact (fără re-citiri). */
        fun Timestamp.toMicros(): Long = seconds * 1_000_000 + nanoseconds / 1_000
        fun Long.toTimestamp(): Timestamp = Timestamp(this / 1_000_000, ((this % 1_000_000) * 1_000).toInt())
    }
}
