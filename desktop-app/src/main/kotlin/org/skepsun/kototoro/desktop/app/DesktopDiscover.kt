package org.skepsun.kototoro.desktop.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.skepsun.kototoro.core.source.SourceContent
import org.skepsun.kototoro.core.source.SourcePreferenceEdit
import org.skepsun.kototoro.core.source.SourcePreferenceValue
import org.skepsun.kototoro.core.source.SourcePreferences
import org.skepsun.kototoro.core.source.SourceRef
import org.skepsun.kototoro.core.ui.buttons.FilledTonalButton
import org.skepsun.kototoro.core.ui.progress.LinearProgressIndicator
import org.skepsun.kototoro.tracking.discovery.PublicTrackingApi
import org.skepsun.kototoro.tracking.discovery.PublicTrackingSite
import org.skepsun.kototoro.tracking.discovery.TrackingMetadata
import org.skepsun.kototoro.tracking.discovery.TrackingScheduleDay
import java.io.Closeable
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

/** The source name prefix of a discover card; covers load its URL directly ([DesktopSession.covers]). */
internal const val DISCOVER_SOURCE_PREFIX = "DISCOVER_"

/** Android's discover categories the shared public API answers without an account. */
internal enum class DesktopDiscoverCategory(val key: String) {
    POPULAR("popular"), RATING("rating"), CALENDAR("calendar"),
}

internal data class DesktopDiscoverState(
    val site: PublicTrackingSite = PublicTrackingSite.BANGUMI,
    val kind: String = "MANGA",
    val category: DesktopDiscoverCategory = DesktopDiscoverCategory.POPULAR,
    /** ISO weekday (Monday 1 … Sunday 7), Bangumi's calendar numbering; only the calendar reads it. */
    val weekday: Int = LocalDate.now().dayOfWeek.value,
    val items: List<TrackingMetadata> = emptyList(),
    val page: Int = 0,
    val loading: Boolean = false,
    val endReached: Boolean = false,
    val error: String? = null,
)

/**
 * Android's discover destination (`NavItem.DISCOVER`) on the shared [PublicTrackingApi] iOS uses: a tracking site's
 * popular, top-rated and airing lists, without signing in. A card is a site entry rather than a source's work, so
 * opening one searches the installed sources for its title — Android's "find on my sources" path.
 *
 * Only the sites the public API serves without a client ID are offered (MyAnimeList and SIMKL need one). The
 * selection is remembered in `desktop_discover`; the lists themselves are fetched again each session.
 */
internal class DesktopDiscover(
    proxy: org.skepsun.kototoro.desktop.runtime.DesktopProxy,
    private val preferences: SourcePreferences,
    private val scope: CoroutineScope,
) : Closeable {
    private val http = HttpClient(Java) {
        engine {
            config {
                proxy(proxy.selector)
                authenticator(DesktopProxyCredentials(proxy))
                connectTimeout(Duration.ofSeconds(10))
            }
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 45_000
        }
    }
    private val api = PublicTrackingApi(http)
    private val mutableState = MutableStateFlow(restore())
    val state: StateFlow<DesktopDiscoverState> = mutableState.asStateFlow()
    private var job: Job? = null

    /** The first visit loads the remembered list; later visits keep what is already on screen. */
    fun open() {
        val current = mutableState.value
        if (current.items.isEmpty() && !current.loading && current.error == null) reload()
    }

    fun select(
        site: PublicTrackingSite? = null,
        kind: String? = null,
        category: DesktopDiscoverCategory? = null,
        weekday: Int? = null,
    ) {
        val previous = mutableState.value
        val nextSite = site ?: previous.site
        var nextKind = kind ?: previous.kind
        if (!nextSite.supports(nextKind)) nextKind = KINDS.first(nextSite::supports)
        var nextCategory = category ?: previous.category
        if (nextCategory == DesktopDiscoverCategory.CALENDAR && !nextSite.supportsCalendar(nextKind)) {
            nextCategory = DesktopDiscoverCategory.POPULAR
        }
        val next = previous.copy(site = nextSite, kind = nextKind, category = nextCategory,
            weekday = weekday ?: previous.weekday)
        if (next == previous) return
        mutableState.value = next
        preferences.edit(SourcePreferenceEdit(changes = mapOf(
            KEY_SITE to SourcePreferenceValue.Text(next.site.name),
            KEY_KIND to SourcePreferenceValue.Text(next.kind),
            KEY_CATEGORY to SourcePreferenceValue.Text(next.category.name),
        )))
        reload()
    }

    fun reload() {
        job?.cancel()
        mutableState.update { it.copy(items = emptyList(), page = 0, loading = false, endReached = false, error = null) }
        loadMore()
    }

    fun loadMore() {
        val current = mutableState.value
        if (current.loading || current.endReached) return
        mutableState.value = current.copy(loading = true, error = null)
        job = scope.launch {
            try {
                val page = current.page + 1
                val batch = api.recommendations(current.site, current.kind, current.category.key, current.weekday, page,
                    day = if (current.category == DesktopDiscoverCategory.CALENDAR) scheduleDay(current.weekday) else null)
                mutableState.update { state ->
                    if (state.site != current.site || state.kind != current.kind || state.category != current.category ||
                        state.weekday != current.weekday) return@update state
                    val known = state.items.mapTo(HashSet()) { it.remoteId }
                    val fresh = batch.filter { known.add(it.remoteId) }
                    state.copy(items = state.items + fresh, page = page, loading = false,
                        // The calendar is one finite list; the rankings end when a page adds nothing new.
                        endReached = fresh.isEmpty() || current.category == DesktopDiscoverCategory.CALENDAR)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.update { it.copy(loading = false, error = error.message ?: error.javaClass.simpleName) }
            }
        }
    }

    private fun restore(): DesktopDiscoverState {
        val values = preferences.snapshot()
        fun text(key: String) = (values[key] as? SourcePreferenceValue.Text)?.value
        val site = SITES.firstOrNull { it.name == text(KEY_SITE) } ?: PublicTrackingSite.BANGUMI
        val kind = text(KEY_KIND)?.takeIf { it in KINDS && site.supports(it) } ?: KINDS.first(site::supports)
        val category = DesktopDiscoverCategory.entries.firstOrNull { it.name == text(KEY_CATEGORY) }
            ?.takeUnless { it == DesktopDiscoverCategory.CALENDAR && !site.supportsCalendar(kind) }
            ?: DesktopDiscoverCategory.POPULAR
        return DesktopDiscoverState(site = site, kind = kind, category = category)
    }

    override fun close() {
        job?.cancel()
        http.close()
    }

    companion object {
        val SITES = listOf(PublicTrackingSite.BANGUMI, PublicTrackingSite.ANILIST, PublicTrackingSite.KITSU,
            PublicTrackingSite.SHIKIMORI, PublicTrackingSite.MANGAUPDATES)
        val KINDS = listOf("MANGA", "NOVEL", "VIDEO")
        private const val KEY_SITE = "site"
        private const val KEY_KIND = "kind"
        private const val KEY_CATEGORY = "category"

        /** This week's [weekday] in the machine's zone, as the seconds the calendar APIs take. */
        fun scheduleDay(weekday: Int, zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)):
            TrackingScheduleDay {
            val date = today.with(DayOfWeek.of(weekday))
            return TrackingScheduleDay(date.atStartOfDay(zone).toEpochSecond(),
                date.plusDays(1).atStartOfDay(zone).toEpochSecond())
        }

        /** A card for the shared grid; the id keeps entries of different sites apart. */
        fun card(item: TrackingMetadata): SourceContent = SourceContent(
            id = (item.service.toLong() shl 56) xor item.remoteId,
            title = item.title,
            altTitles = item.alternateTitles.toSet(),
            url = item.url,
            publicUrl = item.url,
            rating = item.score?.takeIf { it > 0f && item.scoreMax > 0f }?.let { it / item.scoreMax } ?: -1f,
            contentRating = null,
            coverUrl = item.coverUrl?.takeIf(String::isNotBlank),
            tags = emptySet(),
            state = null,
            authors = item.authors.toSet(),
            source = SourceRef(DISCOVER_SOURCE_PREFIX + item.service, "", item.mediaKind),
            description = item.description,
        )
    }
}

private fun discoverKindLabel(kind: String): String = when (kind) {
    "NOVEL" -> desktopText("discover.kind.novel")
    "VIDEO" -> desktopText("discover.kind.video")
    else -> desktopText("discover.kind.manga")
}

private fun discoverCategoryLabel(category: DesktopDiscoverCategory): String = when (category) {
    DesktopDiscoverCategory.POPULAR -> desktopText("discover.category.popular")
    DesktopDiscoverCategory.RATING -> desktopText("discover.category.rating")
    DesktopDiscoverCategory.CALENDAR -> desktopText("discover.category.calendar")
}

/** The discover page: site, kind and list chips over the shared poster grid. */
@Composable
internal fun DesktopDiscoverPage(controller: DesktopController, state: DesktopAppState, enabled: Boolean) {
    val discover = controller.discover
    val current by discover.state.collectAsState()
    LaunchedEffect(Unit) { discover.open() }
    val cards = remember(current.items) { current.items.map(DesktopDiscover::card) }
    val byId = remember(current.items) { current.items.associateBy { DesktopDiscover.card(it).id } }
    val inset = LocalDesktopTopInset.current
    val header: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChipRow {
                DesktopDiscover.SITES.forEach { site ->
                    org.skepsun.kototoro.core.ui.chips.CompactChoicePill(
                        selected = site == current.site, onClick = { discover.select(site = site) }, enabled = enabled,
                        label = site.title, modifier = Modifier.testTag("discover-site:${site.name}"))
                }
            }
            ChipRow {
                DesktopDiscover.KINDS.filter(current.site::supports).forEach { kind ->
                    org.skepsun.kototoro.core.ui.chips.CompactChoicePill(
                        selected = kind == current.kind, onClick = { discover.select(kind = kind) }, enabled = enabled,
                        label = discoverKindLabel(kind), modifier = Modifier.testTag("discover-kind:$kind"))
                }
                Box(Modifier.padding(horizontal = 4.dp))
                DesktopDiscoverCategory.entries
                    .filter { it != DesktopDiscoverCategory.CALENDAR || current.site.supportsCalendar(current.kind) }
                    .forEach { category ->
                        org.skepsun.kototoro.core.ui.chips.CompactChoicePill(
                            selected = category == current.category, onClick = { discover.select(category = category) },
                            enabled = enabled, label = discoverCategoryLabel(category),
                            modifier = Modifier.testTag("discover-category:${category.name}"))
                    }
            }
            if (current.category == DesktopDiscoverCategory.CALENDAR) ChipRow {
                val locale = java.util.Locale.getDefault()
                (1..7).forEach { weekday ->
                    org.skepsun.kototoro.core.ui.chips.CompactChoicePill(
                        selected = weekday == current.weekday, onClick = { discover.select(weekday = weekday) },
                        enabled = enabled,
                        label = DayOfWeek.of(weekday).getDisplayName(java.time.format.TextStyle.SHORT, locale),
                        modifier = Modifier.testTag("discover-weekday:$weekday"))
                }
            }
            if (current.loading && current.items.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            current.error?.let { error ->
                Row(Modifier.fillMaxWidth().testTag("discover-error"), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(desktopText("discover.failed", error), color = Muted, fontSize = 13.sp,
                        modifier = Modifier.weight(1f))
                    FilledTonalButton(onClick = { if (current.items.isEmpty()) discover.reload() else discover.loadMore() },
                        enabled = enabled) { Text(AndroidStrings["try_again"]) }
                }
            }
            Text(desktopText("discover.hint"), color = Muted, fontSize = 12.sp)
        }
    }
    Box(Modifier.fillMaxSize().testTag("discover-panel")) {
        if (cards.isNotEmpty()) {
            ContentGrid(
                contents = cards,
                enabled = enabled,
                covers = controller.session.covers,
                onOpen = { card -> byId[card.id]?.let { controller.searchTitle(it.title) } },
                listMode = state.libraryDisplay.listMode,
                gridSize = state.libraryDisplay.gridSize,
                metaOf = { card ->
                    val item = byId[card.id]
                    listOfNotNull(
                        item?.score?.takeIf { it > 0f }?.let { "★ %.1f".format(it) },
                        item?.year?.toString(),
                        card.authors.firstOrNull(),
                    ).joinToString(" · ").ifBlank { current.site.title }
                },
                onReachEnd = { discover.loadMore() },
                endReached = current.endReached,
                contentPadding = PaddingValues(top = inset),
                header = header,
            )
        } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = inset),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            header()
            if (!current.loading && current.error == null) {
                EmptyPanel(AndroidStrings["discover_empty_title"], desktopText("discover.emptyDetail"))
            }
        }
    }
}

@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) { content() }
}
