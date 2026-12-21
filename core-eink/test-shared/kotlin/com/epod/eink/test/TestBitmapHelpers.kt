package com.epod.eink.test

import android.graphics.Bitmap

/**
 * Allocates an uninitialized [Bitmap] instance via `sun.misc.Unsafe` for pure-JVM unit tests
 * where `android.graphics.Bitmap.createBitmap(...)` returns `null` under `isReturnDefaultValues = true`.
 */
fun allocateTestBitmap(): Bitmap {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
    val unsafe = unsafeField.get(null)
    val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
    return allocateInstance.invoke(unsafe, Bitmap::class.java) as Bitmap
}
