package com.rakib.tappilot

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Point 13: find photos, videos and media files in Downloads, show a small preview, and share them.
 * No delete, move or rename. Hidden albums are never listed. Originals never leave the phone
 * except through a share the user approves.
 */
object Media {
    private val app get() = App.instance

    fun permissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** "all", "some" (Android 14 Select photos) or "none". */
    fun access(): String {
        fun has(p: String) = app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 33 && (has(Manifest.permission.READ_MEDIA_IMAGES) || has(Manifest.permission.READ_MEDIA_VIDEO)) -> "all"
            Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> "some"
            Build.VERSION.SDK_INT < 33 && has(Manifest.permission.READ_EXTERNAL_STORAGE) -> "all"
            else -> "none"
        }
    }

    private fun check() {
        if (!Prefs.mediaOn) throw CmdError("not_enabled", "Photos and files are off. Ask the user to turn on Let AI see photos and files in the app's Settings.")
        if (access() == "none") throw CmdError("not_enabled", "The phone has not given photo access yet. Ask the user to allow it in the app's Settings.")
    }

    private fun collection(kind: Char): Uri = when (kind) {
        'v' -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        'd' -> MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }

    private fun hidden(album: String?): Boolean {
        val a = album?.trim().orEmpty()
        if (a.isEmpty()) return false
        return Prefs.hiddenAlbums.any { it.equals(a, true) }
    }

    /** Albums seen on the phone, for the Hide albums list in Settings. */
    fun albums(): List<String> {
        if (access() == "none") return emptyList()
        val out = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        for (kind in listOf('i', 'v')) {
            try {
                app.contentResolver.query(collection(kind), arrayOf(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME), null, null, null)?.use { c ->
                    while (c.moveToNext()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
            } catch (e: Exception) { }
        }
        return out.toList()
    }

    fun list(type: String, sinceDays: Int?, album: String?, limit: Int): JSONObject {
        check()
        val kind = when (type) { "video" -> 'v'; "download" -> 'd'; else -> 'i' }
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.MIME_TYPE)
        val where = ArrayList<String>()
        val wargs = ArrayList<String>()
        if (sinceDays != null) {
            where.add("${MediaStore.MediaColumns.DATE_ADDED} >= ?")
            wargs.add(((System.currentTimeMillis() / 1000) - sinceDays * 86_400L).toString())
        }
        if (kind == 'd') {
            where.add("${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?")
            wargs.add("Download/%")
        }
        if (!album.isNullOrBlank() && kind != 'd') {
            where.add("${MediaStore.MediaColumns.BUCKET_DISPLAY_NAME} = ?")
            wargs.add(album)
        }
        val out = JSONArray()
        try {
            app.contentResolver.query(collection(kind), cols, where.joinToString(" AND ").ifEmpty { null },
                wargs.toTypedArray().ifEmpty { null }, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext() && out.length() < limit) {
                    val bucket = c.getString(4)
                    if (hidden(bucket)) continue
                    val mime = c.getString(6).orEmpty()
                    val k = if (kind == 'd') (if (mime.startsWith("video")) 'v' else if (mime.startsWith("image")) 'i' else 'd') else kind
                    out.put(JSONObject().put("id", "$k${c.getLong(0)}").put("name", c.getString(1).orEmpty())
                        .put("date", c.getLong(2) * 1000).put("size", c.getLong(3)).put("album", bucket.orEmpty())
                        .put("type", mime))
                }
            }
        } catch (e: SecurityException) {
            throw CmdError("not_enabled", "The phone has not given photo access.")
        }
        val o = JSONObject().put("items", out).put("count", out.length())
        if (access() == "some") o.put("note", "The user gave access to some photos only.")
        if (kind == 'd') o.put("note", "Only photos and videos in Downloads can be seen; other files are not reachable.")
        return o
    }

    private class Item(val uri: Uri, val name: String, val album: String?, val mime: String)

    private fun item(id: String): Item {
        if (id.length < 2 || id[0] !in "ivd") throw CmdError("not_found", "Unknown media id $id.")
        val num = id.substring(1).toLongOrNull() ?: throw CmdError("not_found", "Unknown media id $id.")
        val uri = ContentUris.withAppendedId(collection(id[0]), num)
        val cols = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE)
        try {
            app.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val it = Item(uri, c.getString(0).orEmpty(), c.getString(1), c.getString(2) ?: "application/octet-stream")
                    if (hidden(it.album)) throw CmdError("not_found", "Unknown media id $id.")
                    return it
                }
            }
        } catch (e: SecurityException) {
            throw CmdError("not_found", "No access to $id.")
        }
        throw CmdError("not_found", "Unknown media id $id.")
    }

    fun thumb(id: String, max: Int): Bitmap? = try {
        app.contentResolver.loadThumbnail(item(id).uri, Size(max, max), null)
    } catch (e: CmdError) { throw e } catch (e: Exception) { null }

    /** get_media: preview JPEG as base64. */
    fun preview(id: String, max: Int): Pair<JSONObject, String> {
        check()
        val it = item(id)
        val bmp = thumb(id, max) ?: throw CmdError("failed", "No preview for this item.")
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos)
        return JSONObject().put("id", id).put("name", it.name).put("width", bmp.width).put("height", bmp.height) to
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    fun checkShare(ids: List<String>, toPkg: String?): List<String> {
        check()
        if (ids.isEmpty() || ids.size > 10) throw CmdError("bad_arguments", "Give 1 to 10 ids.")
        if (!toPkg.isNullOrBlank() && Prefs.isBlocked(toPkg)) throw CmdError("blocked_app", "That app is blocked for AI.")
        return ids.map { item(it).name }
    }

    /** share_media (the caller has already asked the user). */
    fun share(svc: PhoneAccessibilityService, ids: List<String>, toPkg: String?, text: String?): JSONObject {
        val items = ids.map { item(it) }
        val uris = ArrayList(items.map { it.uri })
        val mime = items.map { it.mime.substringBefore('/') }.distinct().let { if (it.size == 1) "${it[0]}/*" else "*/*" }
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        send.type = mime
        if (!text.isNullOrBlank()) send.putExtra(Intent.EXTRA_TEXT, text)
        send.clipData = android.content.ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val intent = if (!toPkg.isNullOrBlank()) {
            send.setPackage(toPkg)
            if (send.resolveActivity(svc.packageManager) == null) throw CmdError("not_found", "That app can't take this share.")
            send
        } else Intent.createChooser(send, "Share").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        svc.startActivity(intent)
        return JSONObject().put("ok", true).put("shared", items.size).put("to", toPkg ?: "share sheet")
    }
}
