package echo.music.iad1tya.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.innertube.YouTube
import com.music.innertube.models.Artist
import com.music.innertube.models.SongItem
import com.music.innertube.models.WatchEndpoint
import com.music.innertube.models.YTItem
import com.music.innertube.models.filterExplicit
import com.music.innertube.models.filterVideoSongs
import com.music.innertube.utils.YouTubeUrlParser
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import echo.music.iad1tya.constants.DislikedSongsKey
import echo.music.iad1tya.constants.HideExplicitKey
import echo.music.iad1tya.constants.HideVideoSongsKey
import echo.music.iad1tya.db.MusicDatabase
import echo.music.iad1tya.db.entities.SearchHistory
import echo.music.iad1tya.utils.dataStore
import echo.music.iad1tya.utils.get
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class OnlineSearchSuggestionViewModel
@Inject
constructor(
  @ApplicationContext val context: Context,
  private val database: MusicDatabase,
) : ViewModel() {
  val query = MutableStateFlow("")
  private val _viewState = MutableStateFlow(SearchSuggestionViewState())
  val viewState = _viewState.asStateFlow()

  private fun echo.music.iad1tya.db.entities.Song.toYtSongItem(): SongItem =
    SongItem(
      id = id,
      title = title,
      artists = artists.map { Artist(name = it.name, id = it.id) },
      thumbnail = thumbnailUrl ?: "",
      explicit = song.explicit,
      duration = song.duration.takeIf { it > 0 },
    )

  init {
    viewModelScope.launch {
      combine(query, context.dataStore.data.map { it[DislikedSongsKey].orEmpty() }) { q, disliked ->
          q to
            disliked
              .mapNotNull { it.split("||").getOrNull(1)?.trim()?.lowercase() }
              .filter { it.isNotBlank() }
              .toSet()
        }
        .flatMapLatest { (query, dislikedTitles) ->
          val filterHistory: (List<SearchHistory>) -> List<SearchHistory> = { history ->
            if (dislikedTitles.isEmpty()) history
            else
              history.filterNot { h ->
                val qLower = h.query.trim().lowercase()
                dislikedTitles.any { title ->
                  qLower == title ||
                    (title.length >= 3 && (qLower.contains(title) || title.contains(qLower)))
                }
              }
          }
          val hideExplicit = context.dataStore.get(HideExplicitKey, false)
          val hideVideoSongs = context.dataStore.get(HideVideoSongsKey, false)
          val fromStamp = System.currentTimeMillis() - 86400000L * 30

          if (query.isEmpty()) {
            database.searchHistory().flatMapLatest { rawHistory ->
              flow {
                val filteredHistory = filterHistory(rawHistory)
                val quickLocal =
                  database.quickPicks().first().filter { !it.song.isLocal }.take(12)
                val likedLocal =
                  database.likedSongsByCreateDateAsc().first().filter { !it.song.isLocal }.take(10)
                val topArtists =
                  database.mostPlayedArtists(fromStamp, limit = 8).first().map { it.artist.name }

                val tasteSeedItems =
                  (quickLocal + likedLocal)
                    .distinctBy { it.id }
                    .map { it.toYtSongItem() }
                    .filterExplicit(hideExplicit)
                    .filterVideoSongs(hideVideoSongs)

                val tasteSuggestions =
                  buildList {
                    topArtists.take(4).forEach { add(it) }
                    quickLocal.take(3).forEach { add("${it.title} ${it.artists.firstOrNull()?.name.orEmpty()}".trim()) }
                    likedLocal.take(2).forEach { add(it.title) }
                  }
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(6)

                // Emit instant local personal taste items first
                emit(
                  SearchSuggestionViewState(
                    history = filteredHistory.take(6),
                    suggestions = tasteSuggestions,
                    items = tasteSeedItems.take(8),
                    isPersonalRecommendation = true,
                  ),
                )

                // Enrich with fresh online recommendations seeded from user's top song
                val seedSong = quickLocal.firstOrNull() ?: likedLocal.firstOrNull()
                if (seedSong != null) {
                  val endpoint =
                    YouTube.next(WatchEndpoint(videoId = seedSong.id)).getOrNull()?.relatedEndpoint
                  val related =
                    if (endpoint != null) {
                      YouTube.related(endpoint)
                        .getOrNull()
                        ?.songs
                        .orEmpty()
                        .filterExplicit(hideExplicit)
                        .filterVideoSongs(hideVideoSongs)
                    } else emptyList()
                  if (related.isNotEmpty()) {
                    emit(
                      SearchSuggestionViewState(
                        history = filteredHistory.take(6),
                        suggestions = tasteSuggestions,
                        items = (related.take(6) + tasteSeedItems).distinctBy { it.id }.take(10),
                        isPersonalRecommendation = true,
                      ),
                    )
                  }
                }
              }
            }
          } else {
            flow {
              val parsedUrl = YouTubeUrlParser.parse(query)
              val parsedItem = if (parsedUrl != null) fetchParsedUrlItem(parsedUrl) else null
              val trimmed = query.trim()

              val matchingHistory =
                filterHistory(database.searchHistory().first())
                  .filter {
                    it.query.contains(trimmed, ignoreCase = true) &&
                      !it.query.equals(trimmed, ignoreCase = true)
                  }
                  .take(3)

              val personalTasteMatches =
                (database.quickPicks().first() + database.likedSongsByCreateDateAsc().first())
                  .distinctBy { it.id }
                  .filter { song ->
                    song.title.contains(trimmed, ignoreCase = true) ||
                      song.artists.any { it.name.contains(trimmed, ignoreCase = true) }
                  }
                  .map { it.toYtSongItem() }
                  .filterExplicit(hideExplicit)
                  .filterVideoSongs(hideVideoSongs)
                  .take(3)

              val personalQueryHints =
                personalTasteMatches
                  .map { "${it.title} ${it.artists.firstOrNull()?.name.orEmpty()}".trim() }
                  .filter { it.isNotBlank() && !it.equals(trimmed, ignoreCase = true) }

              // Emit instant local history + personal taste matches immediately while network completes
              if (matchingHistory.isNotEmpty() || personalTasteMatches.isNotEmpty() || parsedItem != null) {
                emit(
                  SearchSuggestionViewState(
                    history = matchingHistory,
                    suggestions = personalQueryHints.distinct().take(4),
                    items = (listOfNotNull(parsedItem) + personalTasteMatches).distinctBy { it.id },
                    isFromLink = parsedUrl != null,
                  ),
                )
              }

              val result =
                if (parsedUrl != null) null else YouTube.searchSuggestions(trimmed).getOrNull()

              val ytQueries =
                result
                  ?.queries
                  .orEmpty()
                  .filter { q -> matchingHistory.none { it.query.equals(q, ignoreCase = true) } }

              val mergedSuggestions =
                (ytQueries + personalQueryHints)
                  .map { it.trim() }
                  .filter { it.isNotBlank() }
                  .distinctBy { it.lowercase() }
                  .take(8)

              val onlineItems =
                result
                  ?.recommendedItems
                  ?.distinctBy { it.id }
                  ?.filterExplicit(hideExplicit)
                  ?.filterVideoSongs(hideVideoSongs)
                  .orEmpty()

              val mergedItems =
                (listOfNotNull(parsedItem) + personalTasteMatches + onlineItems)
                  .distinctBy { it.id }

              emit(
                SearchSuggestionViewState(
                  history = matchingHistory,
                  suggestions = mergedSuggestions,
                  items = mergedItems,
                  isFromLink = parsedUrl != null,
                ),
              )
            }
          }
        }
        .collect { _viewState.value = it }
    }
  }

  private suspend fun fetchParsedUrlItem(parsedUrl: YouTubeUrlParser.ParsedUrl): YTItem? {
    return try {
      when (parsedUrl) {
        is YouTubeUrlParser.ParsedUrl.Video -> {
          YouTube.queue(listOf(parsedUrl.id)).getOrNull()?.firstOrNull()
        }
        is YouTubeUrlParser.ParsedUrl.Artist -> {
          YouTube.artist(parsedUrl.id).getOrNull()?.artist
        }
      }
    } catch (e: Exception) {
      null
    }
  }
}

data class SearchSuggestionViewState(
  val history: List<SearchHistory> = emptyList(),
  val suggestions: List<String> = emptyList(),
  val items: List<YTItem> = emptyList(),
  val isFromLink: Boolean = false,
  val isPersonalRecommendation: Boolean = false,
)
