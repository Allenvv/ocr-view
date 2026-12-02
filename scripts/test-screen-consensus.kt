package com.lab.pm25_capture

// Standalone JVM regression test. Compile together with ScreenReadConsensus.kt.
fun main() {
    fun read(text: String, confidence: Double = .93) = ScreenReadConsensus.Candidate(text, confidence, true)
    val blank = ScreenReadConsensus.Candidate("", 0.0, false)
    fun vote(vararg frames: ScreenReadConsensus.Candidate) = ScreenReadConsensus.decide(frames.toList(), .6)

    check(vote(read("999"), read("9"), read("999", .90)).winner == 2)
    check(vote(read("9"), read("999"), read("9")).winner == -1)
    check(vote(read("999"), read("5800"), read("10000")).winner == -1)
    check(vote(read("999"), read("5800"), read("999")).winner == 0)
    check(vote(read("53"), read("5.3"), read("53")).winner == -1)
    check(vote(read("003"), blank, read("003")).winner == 0)
    check(vote(read("355"), read("355"), read("353")).winner == 0)
    check(vote(read("004"), read("04"), read("004")).winner == 0)
    val missingFirst = ScreenReadConsensus.Candidate("88", .99, false)
    check(vote(missingFirst, read("388"), read("388")).winner == 1)
    check(vote(missingFirst, read("388"), missingFirst).winner == -1)
    check(vote(read("9"), blank, read("9")).winner == 0)
    check(vote(read("10000"), read("10000"), blank).winner == 0)
    check(vote(read("78"), read("78", .59), blank).winner == -1)
    check(vote(read("12"), read("13"), read("14")).winner == -1)
    check(vote(read("003")).winner == -1)
    check(vote(read("003"), read("003")).winner == 0)
    println("ScreenReadConsensus regression checks passed")
}
