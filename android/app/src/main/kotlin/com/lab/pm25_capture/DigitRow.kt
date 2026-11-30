package com.lab.pm25_capture

import kotlin.math.*

/** Detect the common-height row of three emissive digits, not three blob widths. */
internal object DigitRow {
    data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
        val w get() = r-l
        val h get() = b-t
        fun asList() = listOf(l,t,r,b)
    }
    data class Hit(val box: Box, val digits: List<Box>, val score: Double)
    private fun runs(size: Int, gap: Int, active: (Int) -> Boolean): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var start = -1; var last = -1
        for (i in 0 until size) if (active(i)) {
            if (start < 0 || i-last > gap+1) {
                if (start >= 0) out.add(start..last)
                start=i
            }
            last=i
        }
        if (start >= 0) out.add(start..last)
        return out
    }
    private fun rgbMask(w: Int, h: Int, rgb: IntArray, threshold: Int): BooleanArray = BooleanArray(w*h) { i ->
        val p=rgb[i]; val r=p shr 16 and 255; val g=p shr 8 and 255; val b=p and 255
        // Ignore green status LEDs; preserve either white or cool-white strokes.
        max(r,max(g,b)) >= threshold && min(r,b) >= threshold * .68 && g <= max(r,b) + 30
    }
    fun locate(w: Int, h: Int, rgb: IntArray): Hit? {
        if (w < 24 || h < 14) return null
        var best: Hit? = null
        val levels=IntArray(256)
        for (p in rgb) {
            val r=p shr 16 and 255; val g=p shr 8 and 255; val b=p and 255
            if(g<=max(r,b)+30) levels[min(r,b)]++
        }
        var count=0
        val high=levels.indices.reversed().first { count+=levels[it]; count>=max(1,w*h/40) }
        for (threshold in intArrayOf(240, 200, 155, -(high*.72).toInt().coerceAtLeast(55), -(high*.82).toInt().coerceAtLeast(55), -(high*.92).toInt().coerceAtLeast(55), -(high*.62).toInt().coerceAtLeast(50)).distinct()) {
            val mask=if (threshold>0) rgbMask(w,h,rgb,threshold) else BooleanArray(w*h) { i -> val p=rgb[i]; val r=p shr 16 and 255; val g=p shr 8 and 255; val b=p and 255; min(r,b)>=-threshold && g<=max(r,b)+30 }
            // A bottom rule spans several cells in one row; exclude it before grouping.
            for (y in 0 until h) {
                var run=0
                for (x in 0 until w) {
                    run=if (mask[y*w+x]) run+1 else 0
                    if (run >= w*.39) { mask.fill(false,y*w,y*w+w); break }
                }
            }
            val vertical=IntArray(h) { y -> (0 until w).count { x -> mask[y*w+x] &&
                ((y>=2 && mask[(y-2)*w+x]) || (y+2<h && mask[(y+2)*w+x])) } }
            for (band in runs(h,if(h<75) 1 else max(2,h/53)) { vertical[it] >= max(2,w/36) }) {
                val th=band.last-band.first+1
                if (th < max(9,h/9)) continue
                val cols=IntArray(w) { x -> band.count { y -> mask[y*w+x] } }
                val groups=runs(w,if (th<24) 0 else max(1,(th*.10).roundToInt())) { cols[it] >= max(2,th/26) }
                    .mapNotNull { xs ->
                        val ys=band.filter { y -> xs.any { x -> mask[y*w+x] } }
                        if (ys.isEmpty()) null else Box(xs.first,ys.first(),xs.last+1,ys.last()+1)
                    }.filter { it.h >= th*.71 && it.w <= th*.89 && it.w >= max(2,th/34) }
                for (i in 0..groups.size-3) {
                    val cells=groups.subList(i,i+3)
                    val a=cells[0]; val c=cells[2]; val mid=cells[1]
                    val top=cells.minOf { it.t }; val bottom=cells.maxOf { it.b }
                    if (cells.maxOf { it.t }-top > th*.27 || bottom-cells.minOf { it.b } > th*.23) continue
                    val pitch=(c.r-a.r)/2.0
                    if (pitch < th*.29 || pitch > th*1.30 || abs(mid.r-a.r-pitch)>pitch*.43) continue
                    val height=bottom-top
                    val box=Box(max(0,min(a.l,a.r-(height*.60).roundToInt())-max(2,(height*.07).roundToInt())),max(0,top-max(1,height/22)),
                        min(w,c.r+max(2,height/17)),min(h,bottom+max(1,height/22)))
                    val spread=cells.maxOf { it.t }-top + bottom-cells.minOf { it.b }
                    val score=.35*(c.r-a.l)/h + height.toDouble()/h + .25*(1-abs(mid.r-a.r-pitch)/pitch) - .60*spread/th
                    val old=best
                    if (old == null || score>old.score) best=Hit(box,cells.toList(),score)
                }
            }
        }
        return best
    }
    fun consistent(a: Box,b: Box): Boolean =
        abs(a.l-b.l)<=max(a.h,b.h)*.23 && abs(a.r-b.r)<=max(a.h,b.h)*.23 &&
        abs(a.t-b.t)<=max(a.h,b.h)*.18 && abs(a.b-b.b)<=max(a.h,b.h)*.18

    /** Only resolve the specific 1/7 ambiguity when both right stems and the top zone are decisive. */
    fun oneOrSeven(w: Int,h: Int,rgb: IntArray, hit: Hit, slot: Int): Char? {
        val cell=hit.digits[slot]; val tall=cell.h
        val pitch=(hit.digits.last().r-hit.digits.first().r)/2.0
        val span=(pitch*.73).roundToInt().coerceIn(4, max(4,(tall*.83).roundToInt()))
        val x0=max(0,cell.r-span)
        val mask=rgbMask(w,h,rgb,175)
        fun columnRatio(xStart: Int,xEnd: Int,yStart: Int,yEnd: Int): Double {
            val xs=xStart.coerceIn(0,w-1)..xEnd.coerceIn(0,w-1)
            val ys=yStart.coerceIn(0,h-1)..yEnd.coerceIn(0,h-1)
            return xs.count { x -> ys.any { y -> mask[y*w+x] } }.toDouble()/xs.count()
        }
        fun stem(y1: Double,y2: Double): Boolean {
            val rows=(cell.t+(tall*y1).toInt())..(cell.t+(tall*y2).toInt())
            val start=max(cell.l,cell.r-max(2,tall/10))
            return rows.count { y -> (start until cell.r).any { x -> mask[y*w+x] } } >= rows.count()*.75
        }
        if (!stem(.15,.43) || !stem(.57,.87)) return null
        val top=columnRatio(x0+span/8,cell.r-max(3,span/3),cell.t-tall/10,cell.t+tall/10)
        if (cell.w <= tall*.26 && top <= .16) return '1'
        val middle=columnRatio(x0+span/6,cell.r-max(3,span/3),cell.t+(tall*.42).toInt(),cell.t+(tall*.57).toInt())
        val bottom=columnRatio(x0+span/6,cell.r-max(3,span/3),cell.b-max(2,tall/7),cell.b-1)
        val left= (cell.t+(tall*.10).toInt() until cell.b-(tall*.10).toInt()).count { y ->
            (x0 until max(x0+1, x0+span/4)).any { x -> mask[y*w+x] }
        }
        if (cell.w >= tall*.34 && top >= .72 && middle < .40 && bottom < .40 && left <= tall*.24) return '7'
        return null
    }
    private val segmentGlyphs = listOf("1101111", "0000011", "1011101", "1011011", "0110011",
        "1111010", "1111110", "1000011", "1111111", "1111011")

    /** Require all seven regions to be decisively lit or dark, never fill a missing segment. */
    fun decodeSegments(w:Int,h:Int,rgb:IntArray,hit:Hit):String? {
        val mask=rgbMask(w,h,rgb,200)
        val result=StringBuilder(3)
        val height=hit.digits.maxOf { it.b }-hit.digits.minOf { it.t }
        for ((slot,c) in hit.digits.withIndex()) {
            val narrow=oneOrSeven(w,h,rgb,hit,slot)
            if(narrow!=null) { result.append(narrow); continue }
            if(c.w < height*.24) return null
            val top=(c.b-height).coerceAtLeast(0)
            val dx=(c.w*.22).toInt().coerceAtLeast(1)
            val dy=(height*.09).toInt().coerceAtLeast(1)
            fun horizontal(y:Int):Double {
                val xs=(c.l+dx)..(c.r-1-dx)
                val ys=(y-dy).coerceAtLeast(0)..(y+dy).coerceAtMost(h-1)
                return xs.count { x -> ys.any { row -> mask[row*w+x] } }.toDouble()/xs.count().coerceAtLeast(1)
            }
            fun vertical(x1:Int,x2:Int,a:Double,b:Double):Double {
                val ys=(top+(height*a).toInt())..(top+(height*b).toInt())
                return ys.count { y -> (x1..x2).any { x -> mask[y*w+x] } }.toDouble()/ys.count()
            }
            val strengths=listOf(horizontal(top), vertical(c.l,c.l+dx,.19,.40), horizontal(top+height/2),
                horizontal(c.b-1), vertical(c.l,c.l+dx,.61,.83),
                vertical(c.r-1-dx,c.r-1,.61,.83), vertical(c.r-1-dx,c.r-1,.19,.40))
            val pattern=StringBuilder(7)
            for(s in strengths) pattern.append(if(s>=.68) '1' else if(s<=.32) '0' else return null)
            val found=segmentGlyphs.indexOf(pattern.toString())
            if(found<0) return null
            result.append(found)
        }
        return result.toString()
    }}
