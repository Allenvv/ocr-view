package com.lab.pm25_capture

import android.graphics.Bitmap
import android.os.Process
import android.os.StatFs
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class FieldEvidence(private val root: File) {
    private val executor = ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,ArrayBlockingQueue(48)) { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() },"pm25-evidence")
    }
    private var stored: Long? = null // accessed only by the writer
    fun directory(key: String): File {
        require(Regex("[0-9a-f]{32}").matches(key))
        return File(root,key).apply { check(isDirectory || mkdirs()) }
    }
    fun queue(key: String, slot: Long, roiIndex: Int, candidate: Int, metadata:Map<String,Any?>, make: () -> Triple<ScreenPixels, ScreenPixels?, ScreenPixels?>): Map<String,Any> {
        val stem="frames/$slot/roi-$roiIndex/frame-$candidate"
        return try {
            executor.execute {
                val base=runCatching { File(directory(key),stem) }.getOrNull() ?: return@execute
                runCatching {
                    check(base.parentFile!!.let { it.isDirectory || it.mkdirs() })
                    stored=stored ?: root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    ensureCapacity()
                    val (outer,rectified,input)=make()
                    val index=File(base.path+".jsonl")
                    val line=JSONObject(metadata+mapOf("outerImage" to "$stem-outer.png",
                        "rectifiedImage" to if(rectified!=null) "$stem-rectified.png" else null,
                        "modelImage" to if(input!=null) "$stem-model.png" else null)).toString()+"\n"
                    val bytes=line.toByteArray()
                    ensureCapacity(bytes.size.toLong())
                    index.writeBytes(bytes)
                    stored=checkNotNull(stored)+bytes.size
                    png(File(base.path+"-outer.png"),outer)
                    if (rectified!=null) png(File(base.path+"-rectified.png"),rectified)
                    if (input!=null) png(File(base.path+"-model.png"),input)
                }.onFailure {
                    runCatching { File(base.path+"-missing.txt").writeText(it.message ?: "png_write_failed") }
                }
            }
            mapOf("outerImage" to "$stem-outer.png", "missingMarker" to "$stem-missing.txt")
        } catch (_: RejectedExecutionException) { mapOf("imageMissingReason" to "image_queue_full") }
    }
    private fun ensureCapacity(bytes:Long=0) {
        require(checkNotNull(stored)+bytes <= 512L*1024*1024 && StatFs(root.absolutePath).availableBytes > 128L*1024*1024+bytes) { "evidence_storage_limit" }
    }
    private fun png(file:File,pixels:ScreenPixels) {
        ensureCapacity()
        val temp=File(file.path+".tmp")
        val bitmap=Bitmap.createBitmap(pixels.rgb,pixels.w,pixels.h,Bitmap.Config.ARGB_8888)
        try {
            temp.outputStream().buffered().use { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
            val size=temp.length()
            ensureCapacity(size)
            check(temp.renameTo(file))
            stored=checkNotNull(stored)+size
        } finally { bitmap.recycle(); temp.delete() }
    }
    fun export(key:String,output: ()->OutputStream?, done:(Throwable?)->Unit) {
        try {
            executor.execute {
                val result=runCatching {
                    val src=directory(key)
                    ZipOutputStream(requireNotNull(output()).buffered()).use { zip ->
                        src.walkTopDown().filter { it.isFile && (it.extension in setOf("csv","jsonl","png","txt")) }.forEach { file ->
                            zip.putNextEntry(ZipEntry(file.relativeTo(src).invariantSeparatorsPath))
                            file.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                        }
                        zip.putNextEntry(ZipEntry("image-index.jsonl"))
                        val index=File(src,"candidates.jsonl")
                        if(index.isFile) index.forEachLine { line ->
                            val row=JSONObject(line)
                            val candidates=row.optJSONObject("diagnostics")?.optJSONArray("candidates")
                            fun emit(candidate:JSONObject?) {
                                val item=JSONObject().put("batch",row.getString("batch")).put("scheduledAtMs",row.getLong("scheduledAtMs"))
                                    .put("device",row.getString("device")).put("status",row.getString("status"))
                                    .put("index",candidate?.optInt("index") ?: JSONObject.NULL)
                                if(candidate==null) item.put("imageMissingReason", row.optString("error","no_candidate"))
                                else {
                                    val marker=candidate.optString("missingMarker").takeIf { it.isNotEmpty() }?.let { File(src,it) }
                                    for (field in listOf("outerImage","rectifiedImage","modelImage")) {
                                        val path=candidate.optString(field)
                                        val outcome=when {
                                            path.isNotEmpty() && File(src,path).isFile -> JSONObject().put("path",path)
                                            candidate.has("imageMissingReason") -> JSONObject().put("reason",candidate.getString("imageMissingReason"))
                                            path.isEmpty() -> JSONObject().put("reason","not_produced")
                                            else -> JSONObject().put("reason", marker?.takeIf { it.isFile }?.readText() ?: "png_write_failed")
                                        }
                                        item.put(field,outcome)
                                    }
                                }
                                zip.write((item.toString()+"\n").toByteArray())
                            }
                            if(candidates==null || candidates.length()==0) emit(null)
                            else for(i in 0 until candidates.length()) emit(candidates.getJSONObject(i))
                        }
                        zip.closeEntry()
                        zip.putNextEntry(ZipEntry("README.txt"))
                        zip.write("Join by batch + scheduledAtMs + device + candidate index. scheduled.csv is authoritative for final admission: a candidate can have been selected on-device for a later dropped round. image-index.jsonl resolves PNG paths or missing reasons after the writer drains. Model PNG shows the exact resized/padded tensor in RGB for viewing.\n".toByteArray())
                        zip.closeEntry()
                    }
                }
                done(result.exceptionOrNull())
            }
        } catch (e:RejectedExecutionException) { done(e) }
    }
    fun delete(key:String) {
        executor.execute {
            if (Regex("[0-9a-f]{32}").matches(key)) File(root,key).deleteRecursively()
            stored=null
        }
    }
    fun close() = executor.shutdown()
}
