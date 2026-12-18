package com.autocine.player.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Cache leve em disco (JSON) para snapshots de pastas já escaneadas.
 * Permite exibir instantaneamente (<50ms) a lista de vídeos do Pen Drive / SD / Interna
 * logo ao abrir o VIDEON, enquanto a verificação real roda silenciosamente em segundo plano.
 */
class FolderIndexCache(context: Context) {

    private val cacheDir: File by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        File(context.applicationContext.cacheDir, "videon_folder_idx").apply {
            if (!exists()) mkdirs()
        }
    }

    private fun fileForKey(key: String): File {
        val hash = key.hashCode().toUInt().toString(16)
        return File(cacheDir, "idx_$hash.json")
    }

    suspend fun readSnapshot(cacheKey: String): DirectorySnapshot? = withContext(Dispatchers.IO) {
        runCatching {
            val file = fileForKey(cacheKey)
            if (!file.exists() || !file.isFile) return@withContext null
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optString("k") != cacheKey) return@withContext null

            val subsArr = root.optJSONArray("s") ?: JSONArray()
            val subs = ArrayList<FolderEntry>(subsArr.length())
            for (i in 0 until subsArr.length()) {
                val obj = subsArr.getJSONObject(i)
                val pathArr = obj.optJSONArray("p") ?: JSONArray()
                val relPath = ArrayList<String>(pathArr.length())
                for (j in 0 until pathArr.length()) {
                    relPath.add(pathArr.getString(j))
                }
                subs.add(
                    FolderEntry(
                        id = obj.getString("id"),
                        name = obj.getString("n"),
                        relativePath = relPath,
                        sourceLabel = obj.optString("sl", ""),
                        depth = obj.optInt("d", relPath.size),
                        videoCount = obj.optInt("vc", -1),
                        documentId = obj.optString("doc", "")
                    )
                )
            }

            val vidsArr = root.optJSONArray("v") ?: JSONArray()
            val videos = ArrayList<VideoFileItem>(vidsArr.length())
            for (i in 0 until vidsArr.length()) {
                val obj = vidsArr.getJSONObject(i)
                videos.add(
                    VideoFileItem(
                        id = obj.getString("id"),
                        uri = Uri.parse(obj.getString("u")),
                        name = obj.getString("n"),
                        sizeBytes = obj.optLong("sz", 0L),
                        lastModified = obj.optLong("lm", 0L),
                        isSafDocument = obj.optBoolean("saf", false),
                        folderName = obj.optString("fn", ""),
                        folderId = obj.optString("fid", "")
                    )
                )
            }

            DirectorySnapshot(subfolders = subs, videos = videos)
        }.getOrNull()
    }

    suspend fun writeSnapshot(cacheKey: String, snapshot: DirectorySnapshot) = withContext(Dispatchers.IO) {
        runCatching {
            val root = JSONObject()
            root.put("k", cacheKey)

            val subsArr = JSONArray()
            snapshot.subfolders.forEach { sub ->
                val obj = JSONObject()
                obj.put("id", sub.id)
                obj.put("n", sub.name)
                val pathArr = JSONArray()
                sub.relativePath.forEach { pathArr.put(it) }
                obj.put("p", pathArr)
                obj.put("sl", sub.sourceLabel)
                obj.put("d", sub.depth)
                obj.put("vc", sub.videoCount)
                obj.put("doc", sub.documentId)
                subsArr.put(obj)
            }
            root.put("s", subsArr)

            val vidsArr = JSONArray()
            snapshot.videos.forEach { v ->
                val obj = JSONObject()
                obj.put("id", v.id)
                obj.put("u", v.uri.toString())
                obj.put("n", v.name)
                obj.put("sz", v.sizeBytes)
                obj.put("lm", v.lastModified)
                obj.put("saf", v.isSafDocument)
                obj.put("fn", v.folderName)
                obj.put("fid", v.folderId)
                vidsArr.put(obj)
            }
            root.put("v", vidsArr)

            val target = fileForKey(cacheKey)
            val tmp = File(cacheDir, "${target.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }
    }

    fun clearAll() {
        runCatching {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }
}
