package de.markusressel.mkdocseditor.feature.uploads

import org.junit.runners.model.FrameworkMethod
import org.robolectric.RobolectricTestRunner
import org.robolectric.internal.bytecode.InstrumentationConfiguration

/**
 * Robolectric for tests with a real database. A JVM loads a native library for a single class loader only, and other
 * tests load the one of ObjectBox without Robolectric: its classes come from the same loader here.
 */
class ObjectBoxRobolectricTestRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {
    override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration =
        InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method)).apply {
            // all but io.objectbox.kotlin, whose flows have to be those of the code under test
            (('A'..'Z') + ('a'..'z') - 'k').forEach { doNotAcquirePackage("io.objectbox.$it") }
            // Robolectric keeps one class loader per configuration, and compares only the classes of two of them
            doNotAcquireClass("io.objectbox.BoxStore")
        }.build()
}
