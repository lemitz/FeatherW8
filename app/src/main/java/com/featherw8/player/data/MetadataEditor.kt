package com.featherw8.player.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import com.featherw8.player.audio.tags.FlacTags
import com.featherw8.player.audio.tags.Id3v2Tags
import com.featherw8.player.audio.tags.Mp4Tags
import com.featherw8.player.audio.tags.OggTags
import com.featherw8.player.audio.tags.TagFields
import com.featherw8.player.audio.tags.TagFormats
import java.io.File

/**
 * The metadata editor's file-level half: reads and writes [TagFields] through the per-format tag
 * codecs, checks the write access modern Android demands for editing files the app did not create,
 * and nudges the system media indexer afterwards so MediaStore reflects the new tags.
 */
internal object MetadataEditor {

    enum class Access { GRANTED, NEEDS_PERMISSION, NEEDS_SETTINGS }

    fun canEdit(track: MusicTrack): Boolean = track.isTagsEditable

    fun access(context: Context): Access = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            if (Environment.isExternalStorageManager()) Access.GRANTED else Access.NEEDS_SETTINGS
        else ->
            if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                Access.GRANTED
            } else {
                Access.NEEDS_PERMISSION
            }
    }

    /** Where to send the user to grant the access [access] asked for. */
    fun accessIntent(context: Context): Intent {
        val target = Uri.parse("package:${context.packageName}")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, target)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, target)
        }
    }

    fun writePermission(): String = Manifest.permission.WRITE_EXTERNAL_STORAGE

    fun read(track: MusicTrack): TagFields {
        val file = File(track.filePath)
        if (!file.isFile) return TagFields.EMPTY
        return runCatching {
            when {
                track.extension in TagFormats.ID3 -> Id3v2Tags.read(file)
                track.extension in TagFormats.FLAC -> FlacTags.read(file)
                track.extension in TagFormats.OGG -> OggTags.read(file)
                track.extension in TagFormats.MP4 -> Mp4Tags.read(file)
                else -> TagFields.EMPTY
            }
        }.getOrDefault(TagFields.EMPTY)
    }

    /** Writes the tags and rescans the file; false when the format refused or the write failed. */
    fun write(context: Context, track: MusicTrack, fields: TagFields): Boolean {
        val file = File(track.filePath)
        if (!file.isFile) return false
        try {
            when {
                track.extension in TagFormats.ID3 -> Id3v2Tags.write(file, fields)
                track.extension in TagFormats.FLAC -> FlacTags.write(file, fields)
                track.extension in TagFormats.OGG -> OggTags.write(file, fields)
                track.extension in TagFormats.MP4 -> Mp4Tags.write(file, fields)
                else -> return false
            }
        } catch (_: Throwable) {
            return false
        }
        // Let the system re-parse the tags so MediaStore (and every other app) sees them.
        runCatching {
            MediaScannerConnection.scanFile(context, arrayOf(track.filePath), null, null)
        }
        return true
    }
}
