package net.af0.where

import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.concurrent.thread

/** Posts from several threads until killed, printing each msgId and ";" once its post is acknowledged. */
fun main(args: Array<String>) {
    val state = SqliteMailboxState(Path.of(args[0]), clock = { 1_800_000_000_000L })
    repeat(4) { t ->
        thread {
            generateSequence(0) { it + 1 }.forEach { i ->
                val id = "m-$t-$i"
                if (state.post("t-${id.hashCode() % 7}", JsonPrimitive(id), id)) {
                    synchronized(System.out) {
                        println("$id;")
                        System.out.flush()
                    }
                }
            }
        }
    }
}
