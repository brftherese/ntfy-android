package io.heckel.ntfy.player

import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import java.util.IdentityHashMap

/**
 * What the video screen's track menus see (own42). Media3's menu names a track by its language whenever it has one,
 * so a release with five English subtitle tracks read "English" five times (2026-11-28); here each track that has a
 * name of its own ("English (Full Subtitle) [Half-Baked]", "Signs & Songs") is shown by that name, and only English
 * subtitles are offered. A choice in the menu is turned back into the real track before it reaches the player.
 */
@UnstableApi
class NamedTracksPlayer(player: Player) : ForwardingPlayer(player) {
    private var source: Tracks? = null
    private var shown: Tracks = Tracks.EMPTY
    private val real = IdentityHashMap<TrackGroup, TrackGroup>()

    override fun getCurrentTracks(): Tracks {
        val tracks = super.getCurrentTracks()
        if (tracks === source) return shown
        source = tracks
        real.clear()
        shown = Tracks(tracks.groups.mapNotNull { g ->
            if (g.type != C.TRACK_TYPE_TEXT && g.type != C.TRACK_TYPE_AUDIO) return@mapNotNull g
            val formats = (0 until g.length).map { g.getTrackFormat(it) }
            if (g.type == C.TRACK_TYPE_TEXT && formats.none { it.language?.startsWith("en") == true }) return@mapNotNull null
            val named = formats.map { f -> if (f.label.isNullOrBlank()) f else f.buildUpon().setLanguage(null).build() }
            val group = TrackGroup(g.mediaTrackGroup.id, *named.toTypedArray())
            real[group] = g.mediaTrackGroup
            Tracks.Group(group, g.isAdaptiveSupported, IntArray(g.length) { g.getTrackSupport(it) }, BooleanArray(g.length) { g.isTrackSelected(it) })
        })
        return shown
    }

    override fun setTrackSelectionParameters(parameters: TrackSelectionParameters) {
        val b = parameters.buildUpon().clearOverrides()
        for (o in parameters.overrides.values) b.addOverride(TrackSelectionOverride(real[o.mediaTrackGroup] ?: o.mediaTrackGroup, o.trackIndices))
        super.setTrackSelectionParameters(b.build())
    }
}
