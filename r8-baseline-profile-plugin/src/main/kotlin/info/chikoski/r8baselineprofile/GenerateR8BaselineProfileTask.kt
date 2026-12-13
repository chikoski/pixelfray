package info.chikoski.r8baselineprofile

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Generates an ART baseline profile from R8's obfuscation mapping and output DEX files,
 * merging any upstream library profile rules and emitting a human-readable copy for inspection.
 */
@CacheableTask
abstract class GenerateR8BaselineProfileTask : DefaultTask() {
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputArtProfile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mappingFile: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val dexDirectories: ConfigurableFileCollection

    @get:Input
    abstract val includePackages: ListProperty<String>

    @get:Input
    abstract val includeClasses: ListProperty<String>

    @get:Input
    abstract val excludePackages: ListProperty<String>

    @get:Input
    abstract val excludeClasses: ListProperty<String>

    @get:Input
    abstract val startupPackages: ListProperty<String>

    @get:Input
    abstract val startupClasses: ListProperty<String>

    @get:Input
    abstract val defaultMethodFlags: Property<String>

    @get:Input
    abstract val startupMethodFlags: Property<String>

    @get:Input
    abstract val includeLibraryProfiles: Property<Boolean>

    @get:Input
    abstract val includeAbstractOrNativeMethods: Property<Boolean>

    @get:OutputFile
    abstract val outputArtProfile: RegularFileProperty

    @get:OutputFile
    abstract val readableProfileOutput: RegularFileProperty

    @TaskAction
    fun generate() {
        val defaultMask = ProfileFlags.parseMethodFlags(defaultMethodFlags.get())
        val startupMask = ProfileFlags.parseMethodFlags(startupMethodFlags.get())

        val filter = ProfileRulesFilter(
            includePackages = includePackages.get(),
            includeClasses = includeClasses.get(),
            excludePackages = excludePackages.get(),
            excludeClasses = excludeClasses.get(),
            startupPackages = startupPackages.get(),
            startupClasses = startupClasses.get(),
        )

        val mappingIndex = R8MappingParser.parse(mappingFile.get().asFile, filter)
        val dexClasses = DexClassMethodReader.readDexDirectories(dexDirectories.files)
        val upstreamFile = if (inputArtProfile.isPresent) inputArtProfile.get().asFile else null

        val result = ArtProfileMerger.merge(
            upstreamProfileFile = upstreamFile,
            mappingIndex = mappingIndex,
            dexClasses = dexClasses,
            defaultFlagsMask = defaultMask,
            startupFlagsMask = startupMask,
            includeLibraryProfiles = includeLibraryProfiles.get(),
            includeAbstractOrNativeMethods = includeAbstractOrNativeMethods.get(),
        )

        val outProfile = outputArtProfile.get().asFile
        outProfile.parentFile?.mkdirs()
        outProfile.writeText(result.obfuscatedHrf, Charsets.UTF_8)

        val outReadable = readableProfileOutput.get().asFile
        outReadable.parentFile?.mkdirs()
        outReadable.writeText(result.readableHrf, Charsets.UTF_8)

        logger.info(
            "R8 baseline profile generated: {} generated classes, {} generated methods ({} startup), " +
                "{} library classes, {} library methods",
            result.stats.generatedClassCount,
            result.stats.generatedMethodCount,
            result.stats.startupMethodCount,
            result.stats.libraryClassCount,
            result.stats.libraryMethodCount,
        )
    }
}
