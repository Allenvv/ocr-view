package com.lab.pm25_capture

import kotlin.math.*

/** Find the complete oriented row in source space, then sample only that quadrilateral. */
internal object IntegerRow {
    data class Fit(val pose:RowPose,val raster:ScreenPixels,val box:DigitRow.Box,val digits:Int,val score:Double,val led:Boolean=false) {
        fun quad()=pose.quad(box,raster)
        fun crop()=ScreenPixels(box.w,box.h,IntArray(box.w*box.h) { i ->
            val x=box.l+i%box.w+.5; val y=box.t+i/box.w+.5
            raster.color(pose.x(x,y,raster.w,raster.h),pose.y(x,y,raster.w,raster.h))
        })
    }

    private data class Ink(val pixels:IntArray,val edge:Boolean)
    private data class Projected(val box:DigitRow.Box,val area:Int,val edge:Boolean)
    val angles=listOf(0)+(8..56 step 4).flatMap { listOf(-it,it) }

    // Segment once in the unrotated source: artificial corners of a rotated canvas
    // cannot be mistaken for ink, and strokes touching the original ROI edge stay visible.
    private fun components(p:ScreenPixels):List<List<Ink>> {
        val (w,h)=p
        if(w<14 || h<14) return emptyList()
        val gray=IntArray(w*h) { i ->
            val rgb=p.rgb[i]; (77*(rgb shr 16 and 255)+150*(rgb shr 8 and 255)+29*(rgb and 255)) shr 8
        }
        val border=IntArray(256)
        for(i in gray.indices) if(i%w==0 || i%w==w-1 || i/w==0 || i/w==h-1) border[gray[i]]++
        var count=0
        val bg=border.indices.first { count+=border[it]; count>=w+h-2 }
        return listOf(1,-1).mapNotNull { sign ->
            val contrast=IntArray(gray.size) { (gray[it]-bg)*sign }
            val levels=IntArray(256)
            contrast.forEach { if(it>0) levels[it]++ }
            var tail=0
            val peak=(255 downTo 1).firstOrNull { tail+=levels[it]; tail>=max(5,w*h/120) } ?: return@mapNotNull null
            if(peak<34) return@mapNotNull null
            val mask=BooleanArray(gray.size) { contrast[it]>=max(29.0,peak*.55) }
            val queue=IntArray(gray.size)
            val out=mutableListOf<Ink>()
            for(i in mask.indices) {
                if(!mask[i]) continue
                var head=0; var size=1; var edge=false
                queue[0]=i; mask[i]=false
                while(head<size) {
                    val k=queue[head++]; val x=k%w; val y=k/w
                    if(x<=1 || y<=1 || x>=w-2 || y>=h-2) edge=true
                    for(yy in max(0,y-1)..min(h-1,y+1)) for(xx in max(0,x-1)..min(w-1,x+1)) {
                        val j=yy*w+xx
                        if(mask[j]) { queue[size++]=j; mask[j]=false }
                    }
                }
                if(size>=max(8,w*h/550)) out.add(Ink(queue.copyOf(size),edge))
            }
            out.takeIf { it.isNotEmpty() }
        }
    }

    private fun locate(p:ScreenPixels,ink:List<List<Ink>>,angle:Int):Fit? {
        val (w,h)=p
        val pose=RowPose(angle)
        val inverse=RowPose(-angle)
        var best:Fit?=null
        for(polarity in ink) {
            val parts=polarity.map { component ->
                var l=Double.POSITIVE_INFINITY; var t=l; var r=Double.NEGATIVE_INFINITY; var b=r
                for(i in component.pixels) {
                    val x=i%w+.5; val y=i/w+.5
                    val u=inverse.x(x,y,w,h); val v=inverse.y(x,y,w,h)
                    l=min(l,u);r=max(r,u);t=min(t,v);b=max(b,v)
                }
                Projected(DigitRow.Box(floor(l).toInt(),floor(t).toInt(),ceil(r).toInt(),ceil(b).toInt()),component.pixels.size,component.edge)
            }
            val glyphs=parts.filter { (box,area,edge) ->
                !edge && box.h>=max(9.0,min(w,h)*.14) && box.w>=2 && box.w<=box.h*1.08 &&
                    area>=box.h*1.5 && area in (box.w*box.h*.14).toInt()..(box.w*box.h*.92).toInt()
            }
            for(seed in glyphs) {
                val base=seed.box
                val row=glyphs.filter { abs(it.box.t-base.t)<=base.h*.26 && abs(it.box.b-base.b)<=base.h*.26 }.sortedBy { it.box.l }
                if(row.size !in 1..6 || row.zipWithNext().any { (a,b)-> b.box.l-a.box.r !in -2..(base.h*.58).toInt() }) continue
                val l=row.minOf { it.box.l }; val r=row.maxOf { it.box.r }; val t=row.minOf { it.box.t }; val b=row.maxOf { it.box.b }
                val height=b-t
                val minArea=row.minOf { it.area }
                // Do not accept an isolated glyph if other substantial strokes sit beside it,
                // or a neighbour was cut by the original ROI. Small/far decorations are OK.
                if(parts.any { part ->
                    if(part in row) false else {
                        val q=part.box
                        val common=min(b,q.b)-max(t,q.t)
                        val gap=max(l-q.r,q.l-r)
                        val nearby=gap<=height*.72 && common>=min(height,q.h)*.48
                        val similar=q.h>=height*.56 && part.area>=minArea*.26 && q.w<=q.h*1.32
                        val clipped=part.edge && part.area>=max(8.0,minArea*.025) && q.h>=height*.10
                        val centerDistance=hypot((q.l+q.r-l-r)*.5,(q.t+q.b-t-b)*.5)
                        val adjacentToMember=row.any { glyph ->
                            val g=glyph.box
                            hypot((q.l+q.r-g.l-g.r)*.5,(q.t+q.b-g.t-g.b)*.5)<=g.h*1.22
                        }
                        (nearby || adjacentToMember || (row.size==1 && centerDistance<=height*1.55)) && (similar || clipped)
                    }
                }) continue
                // The unpadded ink and its safety margin must lie inside the *source* ROI.
                val maxPad=max(2,(height*.10).roundToInt())
                val box=(maxPad downTo 1).firstNotNullOfOrNull { pad ->
                    DigitRow.Box(l-pad,t-pad,r+pad,b+pad).takeIf { candidate ->
                        pose.quad(candidate,p).all { (x,y)-> x in 0.0..1.0 && y in 0.0..1.0 }
                    }
                } ?: continue
                val spread=row.maxOf { it.box.t }-t+b-row.minOf { it.box.b }
                val score=row.size*.40+height.toDouble()/min(w,h)-spread.toDouble()/height*1.30-abs(angle)*.002
                if(score>(best?.score ?: Double.NEGATIVE_INFINITY)) best=Fit(pose,p,box,row.size,score)
            }
        }
        return best
    }

    fun observe(source:ScreenPixels,pose:RowPose):Fit? = locate(source,components(source),pose.angle)

    /** Lock row position, not value/width; compare the oriented box after mapping back. */
    fun sameRow(a:Fit,b:Fit):Boolean {
        val u=a.quad(); val v=b.quad()
        fun overlaps(axis:(Pair<Double,Double>)->Double)=max(u.minOf(axis),v.minOf(axis))<min(u.maxOf(axis),v.maxOf(axis))
        // Preserve room for changes in digit count and moderate pose changes.
        val old=(u[0].second+u[2].second)/2
        val now=(v[0].second+v[2].second)/2
        val height=max(u.maxOf { it.second }-u.minOf { it.second },v.maxOf { it.second }-v.minOf { it.second })
        return overlaps { it.first } && overlaps { it.second } && abs(old-now)<=height*.42
    }

    fun follow(source:ScreenPixels,anchor:Fit,withinBudget:()->Boolean):Fit? {
        if(!withinBudget()) return null
        val ink=if(anchor.led) emptyList() else components(source)
        val led=if(anchor.led) LedRow.mask(source) else null
        if(anchor.led && led==null) return null
        val base=anchor.pose.angle
        var best:Fit?=null
        for(delta in listOf(0,-4,4,-8,8,-12,12)) {
            if(!withinBudget()) break
            val fit=(if(led==null) locate(source,ink,base+delta) else LedRow.locate(source,led,base+delta))
                ?.takeIf { sameRow(anchor,it) && (!anchor.led || sameLedExtent(anchor,it)) } ?: continue
            if(fit.score>(best?.score ?: Double.NEGATIVE_INFINITY)) best=fit
            if(delta==0 && fit.digits==anchor.digits && fit.score>=anchor.score-.08) break
        }
        return best
    }

    data class TrackedFrame(val fit:Fit?,val recovered:Boolean=false)

    fun trackRound(frames:List<ScreenPixels>,anchor:Fit,withinBudget:()->Boolean):List<TrackedFrame> {
        // Track normally first; a new digit count is allowed when it appears consistently.
        val tracked=frames.map { TrackedFrame(follow(it,anchor,withinBudget)) }
        if(anchor.led || anchor.digits!=3) return tracked
        val budgetAnchor=tracked.firstNotNullOfOrNull { it.fit?.takeIf { f -> f.digits==3 } } ?: anchor
        return tracked.mapIndexed { i,item ->
            val fit=item.fit
            if(fit!=null && !looksTruncated(fit,budgetAnchor)) item
            else recoverThree(frames[i],budgetAnchor,withinBudget)?.let { TrackedFrame(it,true) } ?: item
        }
    }

    /** Recover a disconnected three-glyph frame only near a confirmed full-row reference. */
    fun recoverThree(source:ScreenPixels,anchor:Fit,withinBudget:()->Boolean):Fit? {
        if(anchor.digits!=3 || !withinBudget()) return null
        val mask=LedRow.mask(source) ?: return null
        val quad=anchor.quad()
        var best:Fit?=null
        for(delta in listOf(0,-4,4,-8,8)) {
            if(!withinBudget()) break
            val fit=LedRow.locate(source,mask,anchor.pose.angle+delta,quad) ?: continue
            if(!sameRow(anchor,fit) || !sameLedExtent(anchor,fit) || !sameLedExtent(fit,anchor)) continue
            if(fit.score>(best?.score ?: Double.NEGATIVE_INFINITY)) best=fit
        }
        return best
    }

    /** A shorter row aligned with the right edge of wider same-cycle ink may be a dropped leading digit. */
    fun looksTruncated(short:Fit,wide:Fit):Boolean {
        if(short.digits>=wide.digits || !sameRow(short,wide)) return false
        val inverse=RowPose(-wide.pose.angle); val p=wide.raster
        fun extent(f:Fit)=f.quad().map { (x,y) -> inverse.x(x*p.w,y*p.h,p.w,p.h) }
        val a=extent(short); val b=extent(wide); val pitch=(b.max()-b.min())/wide.digits
        return b.max()-a.max() in -pitch*.55..pitch*.55 && a.min()-b.min()>=pitch*.45
    }

    fun probe(source:ScreenPixels,led:Boolean=false):Fit? {
        if(led) {
            val mask=LedRow.mask(source) ?: return null
            return LedRow.angles.mapNotNull { LedRow.locate(source,mask,it) }.maxByOrNull { it.score }
        }
        val ink=components(source)
        return angles.mapNotNull { locate(source,ink,it) }.maxByOrNull { it.score }
    }

    private fun sameLedExtent(a:Fit,b:Fit):Boolean {
        val u=a.quad(); val v=b.quad()
        val span=u.maxOf { it.first }-u.minOf { it.first }
        return a.digits==b.digits && abs(u.maxOf { it.first }-v.maxOf { it.first })<=span*.25 &&
            (v.maxOf { it.first }-v.minOf { it.first })>=span*.66
    }

    fun confirmLed(images:List<ScreenPixels>,order:List<Int> = LedRow.angles,withinBudget:()->Boolean):Fit? {
        if(images.size<2 || !withinBudget()) return null
        val inputs=images.mapNotNull { image -> LedRow.mask(image)?.let { image to it } }
        if(inputs.size<2) return null
        var best:Fit?=null
        var score=Double.NEGATIVE_INFINITY
        for(angle in order) {
            if(!withinBudget()) break
            val seen=mutableListOf<Fit>()
            for((image,mask) in inputs) {
                if(!withinBudget()) break
                val fit=LedRow.locate(image,mask,angle) ?: continue
                for(other in seen) if(sameRow(other,fit) && sameLedExtent(other,fit) && sameLedExtent(fit,other)) {
                    val mean=(fit.score+other.score)/2
                    if(mean>score) { best=fit; score=mean }
                }
                seen.add(fit)
            }
        }
        return best
    }

    fun confirm(images:List<ScreenPixels>,order:List<Int> = angles,withinBudget:()->Boolean):Fit? {
        if(images.size<2) return null
        val inputs=images.map { it to components(it) }
        var best:Fit?=null
        var score=Double.NEGATIVE_INFINITY
        for(angle in order) {
            if(!withinBudget()) break
            val seen=mutableListOf<Fit>()
            for((image,ink) in inputs) {
                if(!withinBudget()) break
                val fit=locate(image,ink,angle) ?: continue
                for(other in seen) if(sameRow(other,fit)) {
                    // A single connected glyph supplies no reliable baseline angle.
                    if(angle!=0 && fit.digits==1 && other.digits==1) continue
                    val mean=(fit.score+other.score)/2
                    if(mean>score) { best=fit; score=mean }
                }
                seen.add(fit)
            }
        }
        return best
    }

    fun accepts(text:String,digits:Int):Boolean = digits in 1..6 && text.length==digits && text.all { it in '0'..'9' }
}
