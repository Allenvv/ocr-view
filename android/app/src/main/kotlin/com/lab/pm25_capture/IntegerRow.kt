package com.lab.pm25_capture

import kotlin.math.*

/** Variable-width printed integer rows. The fixed three-digit LED path stays separate. */
internal object IntegerRow {
    data class Fit(val pose:RowPose,val raster:ScreenPixels,val box:DigitRow.Box,val digits:Int,val score:Double) {
        fun crop()=raster.crop(box)
        fun quad()=pose.quad(box,raster)
    }

    private fun locate(p:ScreenPixels,pose:RowPose):Fit? {
        val (w,h)=p
        if(w<14 || h<14) return null
        val gray=IntArray(w*h) { i ->
            val rgb=p.rgb[i]; (77*(rgb shr 16 and 255)+150*(rgb shr 8 and 255)+29*(rgb and 255)) shr 8
        }
        val border=(0 until gray.size).filter { it%w==0 || it%w==w-1 || it/w==0 || it/w==h-1 }.map { gray[it] }.sorted()
        val bg=border[border.size/2]
        var best:Fit?=null
        for(sign in listOf(1,-1)) {
            val contrast=IntArray(gray.size) { (gray[it]-bg)*sign }
            val levels=IntArray(256)
            contrast.forEach { if(it>0) levels[it]++ }
            var tail=0
            val peak=(255 downTo 1).firstOrNull { tail+=levels[it]; tail>=max(5,w*h/100) } ?: continue
            if(peak<34) continue
            val mask=BooleanArray(gray.size) { contrast[it]>=max(29.0,peak*.55) }
            val seen=BooleanArray(gray.size)
            val queue=IntArray(gray.size)
            val glyphs=mutableListOf<DigitRow.Box>()
            for(i in mask.indices) {
                if(seen[i] || !mask[i]) continue
                var l=w; var r=0; var t=h; var b=0
                var head=0; var count=1; queue[0]=i; seen[i]=true
                while(head<count) {
                    val k=queue[head++]; val x=k%w; val y=k/w
                    l=min(l,x);r=max(r,x+1);t=min(t,y);b=max(b,y+1)
                    for(yy in max(0,y-1)..min(h-1,y+1)) for(xx in max(0,x-1)..min(w-1,x+1)) {
                        val j=yy*w+xx
                        if(mask[j] && !seen[j]) { queue[count++]=j; seen[j]=true }
                    }
                }
                val box=DigitRow.Box(l,t,r,b)
                if(box.h>=max(9.0,h*.20) && box.w>=2 && box.w<=box.h*1.07 &&
                    count>=box.h*1.5 && count in (box.w*box.h*.15).toInt()..(box.w*box.h*.92).toInt()) glyphs.add(box)
            }
            for(seed in glyphs) {
                val row=glyphs.filter { abs(it.t-seed.t)<=seed.h*.25 && abs(it.b-seed.b)<=seed.h*.25 }.sortedBy { it.l }
                if(row.size !in 1..6 || row.zipWithNext().any { (a,b)-> b.l-a.r !in 0..(seed.h*.65).toInt() }) continue
                val l=row.first().l; val r=row.last().r; val t=row.minOf { it.t }; val b=row.maxOf { it.b }
                val pad=max(2,((b-t)*.10).roundToInt())
                // Don't return only the remaining glyphs of a row clipped by the ROI.
                if(l<2 || r>w-2 || t<2 || b>h-2) continue
                if((max(0,t-1) until min(h,b+1)).any { y -> mask[y*w] || mask[y*w+w-1] } ||
                    (l until r).any { x -> mask[x] || mask[(h-1)*w+x] }) continue
                val box=DigitRow.Box(max(0,l-pad),max(0,t-pad),min(w,r+pad),min(h,b+pad))
                val spread=row.maxOf { it.t }-t+b-row.minOf { it.b }
                val score=(b-t).toDouble()/h+row.size*.12-spread.toDouble()/(b-t)-abs(pose.angle)*.004
                val fit=Fit(pose,p,box,row.size,score)
                if(fit.quad().all { (x,y)-> x in 0.0..1.0 && y in 0.0..1.0 } && score>(best?.score ?: -1.0)) best=fit
            }
        }
        return best
    }

    fun observe(source:ScreenPixels,pose:RowPose):Fit?=locate(pose.rectify(source),pose)

    fun sameRow(a:Fit,b:Fit):Boolean {
        val u=a.box; val v=b.box
        val h=max(u.h,v.h)
        return abs(u.t-v.t)<=h*.23 && abs(u.b-v.b)<=h*.23 && max(u.l,v.l)<min(u.r,v.r)
    }

    fun probe(source:ScreenPixels):Fit? = listOf(0,-8,8,-16,16,-24,24).mapNotNull { observe(source,RowPose(it)) }.maxByOrNull { it.score }

    fun confirm(images:List<ScreenPixels>,withinBudget:()->Boolean):Fit? {
        var best:Fit?=null
        for(angle in listOf(0,-8,8,-16,16,-24,24)) {
            if(!withinBudget()) break
            val pose=RowPose(angle)
            val seen=mutableListOf<Fit>()
            for(image in images) {
                if(!withinBudget()) break
                val fit=observe(image,pose) ?: continue
                if(seen.any { sameRow(it,fit) } && fit.score>(best?.score ?: -1.0)) best=fit
                seen.add(fit)
            }
        }
        return best
    }

    fun accepts(text:String,digits:Int):Boolean = text.length==digits && text.all { it in '0'..'9' }
}
