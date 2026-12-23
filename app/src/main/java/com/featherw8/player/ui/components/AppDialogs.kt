package com.featherw8.player.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalTextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.featherw8.player.audio.tags.TagFields
import com.featherw8.player.data.MetadataEditor
import com.featherw8.player.data.MusicTrack
import com.featherw8.player.ui.model.UserPlaylist
import com.featherw8.player.ui.theme.CardBlack
import com.featherw8.player.ui.theme.FeatherRed
import com.featherw8.player.ui.theme.MutedText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Stateless dialogs of the app. The state that decides whether one is shown, and what happens when
// it is confirmed, stays with the caller (FeatherW8App); these only draw the dialog and report taps.

@Composable
internal fun ChangeCoverDialog(
    hasCustomCover: Boolean,
    onChooseImage: () -> Unit,
    onUseOriginal: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change cover") },
        text = {
            Column {
                Text("Choose an image file to use as this track's cover.", color = MutedText)
                TextButton(onClick = onChooseImage, modifier = Modifier.fillMaxWidth()) { Text("Choose image") }
                if (hasCustomCover) {
                    TextButton(onClick = onUseOriginal, modifier = Modifier.fillMaxWidth()) {
                        Text("Use original cover", color = MutedText)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = CardBlack
    )
}

@Composable
internal fun PlaylistActionsDialog(
    playlist: UserPlaylist,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(playlist.name) },
        text = {
            Column {
                TextButton(onClick = onRename, modifier = Modifier.fillMaxWidth()) { Text("Rename playlist") }
                TextButton(onClick = onDelete, modifier = Modifier.fillMaxWidth()) {
                    Text("Delete playlist", color = FeatherRed)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = CardBlack
    )
}

@Composable
internal fun RenamePlaylistDialog(
    name: String,
    onNameChange: (String) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename playlist") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                label = { Text("Playlist name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(enabled = name.trim().isNotEmpty(), onClick = onSave) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = CardBlack
    )
}

@Composable
internal fun DeletePlaylistDialog(playlist: UserPlaylist, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete playlist?") },
        text = { Text("Delete “${playlist.name}”? Its tracks will remain in your library.") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Delete", color = FeatherRed) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = CardBlack
    )
}

/** Confirms deleting audio files from the device; one file shows its title, several show a count. */
@Composable
internal fun DeleteTracksDialog(tracks: List<MusicTrack>, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val single = tracks.size == 1
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (single) "Delete file?" else "Delete files?") },
        text = {
            Text(
                if (single) tracks.first().title else "Delete ${tracks.size} selected audio files? This can't be undone.",
                fontFamily = FontFamily.SansSerif
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(if (single) "Delete file" else "Delete files", color = FeatherRed) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = CardBlack
    )
}

/**
 * The metadata editor: one text field per tag the codecs write. The form state is the dialog's own
 * (keyed by track, reset on every opening); whether to show it and what to do on Save stay with the
 * caller. Blank fields mean "no tag": they clear the field in the file on save.
 */
@Composable
internal fun MetadataEditorDialog(track: MusicTrack, onSave: (TagFields) -> Unit, onDismiss: () -> Unit) {
    var fields by remember(track.id) { mutableStateOf(TagFields.EMPTY) }
    var loaded by remember(track.id) { mutableStateOf(false) }
    LaunchedEffect(track.id) {
        val read = withContext(Dispatchers.IO) { MetadataEditor.read(track) }
        // Seed the blanks with what the library shows, so a tagless file starts from known values.
        fields = read.copy(
            title = read.title.ifBlank { track.title },
            artist = read.artist.ifBlank { track.artist },
            album = read.album.ifBlank { track.album }
        )
        loaded = true
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit metadata") },
        text = {
            if (!loaded) {
                Text("Reading tags…", color = MutedText)
            } else {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MetadataField("Title", fields.title) { fields = fields.copy(title = it) }
                    MetadataField("Artist", fields.artist) { fields = fields.copy(artist = it) }
                    MetadataField("Album", fields.album) { fields = fields.copy(album = it) }
                    MetadataField("Album artist", fields.albumArtist) { fields = fields.copy(albumArtist = it) }
                    MetadataField("Genre", fields.genre) { fields = fields.copy(genre = it) }
                    MetadataField("Year", fields.year) { fields = fields.copy(year = it) }
                    MetadataField("Track number", fields.trackNumber) { fields = fields.copy(trackNumber = it) }
                    MetadataField("Composer", fields.composer) { fields = fields.copy(composer = it) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(fields) }, enabled = loaded) { Text("Save", color = FeatherRed) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = CardBlack
    )
}

@Composable
private fun MetadataField(label: String, value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.SansSerif, fontSize = 13.sp)
    )
}
