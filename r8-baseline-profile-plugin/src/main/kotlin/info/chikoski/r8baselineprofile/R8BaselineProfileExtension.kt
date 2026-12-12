package info.chikoski.r8baselineprofile

import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import javax.inject.Inject

/**
 * Configuration DSL for the `info.chikoski.r8-baseline-profile` Gradle plugin.
 */
abstract class R8BaselineProfileExtension @Inject constructor(objects: ObjectFactory) {
    /** Enables or disables R8-derived baseline profile generation for matching variants. */
    val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Package prefixes whose surviving R8 classes and methods are included in the profile. */
    val includePackages: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Fully qualified class names (plus inner/synthetic `$` classes) included in the profile. */
    val includeClasses: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Package prefixes excluded from the profile even if matched by [includePackages]. */
    val excludePackages: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Fully qualified class names excluded from the profile even if matched by include rules. */
    val excludeClasses: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Package prefixes promoted to [startupMethodFlags]. */
    val startupPackages: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Fully qualified class names (plus inner/synthetic `$` classes) promoted to [startupMethodFlags]. */
    val startupClasses: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** HRF method flags applied to regular matched methods (default `HPL`). */
    val defaultMethodFlags: Property<String> = objects.property(String::class.java).convention("HPL")

    /** HRF method flags applied to startup-matched methods (default `HSPL`). */
    val startupMethodFlags: Property<String> = objects.property(String::class.java).convention("HSPL")

    /** Preserves upstream library-bundled ART profile rules alongside generated rules. */
    val includeLibraryProfiles: Property<Boolean> = objects.property(Boolean::class.java).convention(true)

    /** Includes abstract and native methods (`codeOff == 0` in DEX) when true. */
    val includeAbstractOrNativeMethods: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /** Optional explicit set of minified variant names to process; empty processes all minified variants. */
    val variantNames: SetProperty<String> = objects.setProperty(String::class.java).convention(emptySet())
}
