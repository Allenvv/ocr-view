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
    fun queue(key: String, slot: Long, roiIndex: Int, candidate: Int, metadata:Map<String,Any?>, make: () -> Pair<ScreenPixels, ScreenPixels?>): Map<String,Any> {
        val stem="frames/$slot/roi-$roiIndex/frame-$candidate"
        return try {
            executor.execute {
                val base=runCatching { File(directory(key),stem) }.getOrNull() ?: return@execute
                runCatching {
                    check(base.parentFile!!.let { it.isDirectory || it.mkdirs() })
                    val used=stored ?: root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    stored=used
                    require(used < 512L*1024*1024 && StatFs(root.absolutePath).availableBytes > 128L*1024*1024) { "evidence_storage_limit" }
                    val (outer,input)=make()
                    File(base.path+".jsonl").writeText(JSONObject(metadata+mapOf("outerImage" to "$stem-outer.png",
                        "modelImage" to if(input!=null) "$stem-model.png" else null)).toString()+"\n")
                    stored=(stored ?: 0)+png(File(base.path+"-outer.png"),outer)
                    if (input!=null) stored=(stored ?: 0)+png(File(base.path+"-model.png"),input)
                }.onFailure {
                    runCatching { File(base.path+"-missing.txt").writeText(it.message ?: "png_write_failed") }
                }
            }
            mapOf("outerImage" to "$stem-outer.png", "missingMarker" to "$stem-missing.txt")
        } catch (_: RejectedExecutionException) { mapOf("imageMissingReason" to "image_queue_full") }
    }
    private fun png(file:File,pixels:ScreenPixels):Long {
        val temp=File(file.path+".tmp")
        val bitmap=Bitmap.createBitmap(pixels.rgb,pixels.w,pixels.h,Bitmap.Config.ARGB_8888)
        try {
            temp.outputStream().buffered().use { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
            check(temp.renameTo(file))
            return file.length()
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
                        zip.putNextEntry(ZipEntry("README.txt"))
                        zip.write("Join by batch + scheduledAtMs + device + candidate index. scheduled.csv is authoritative for final admission: a candidate can have been selected on-device for a later dropped round. For absent PNGs check missingMarker; no marker means storage/write unavailable. Model PNG shows the exact resized/padded tensor in RGB for viewing.\n".toByteArray())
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
