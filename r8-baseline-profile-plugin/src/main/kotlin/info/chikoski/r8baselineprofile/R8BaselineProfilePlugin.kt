package info.chikoski.r8baselineprofile

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.artifact.impl.ArtifactsImpl
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.ApplicationVariant
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Provider

/**
 * Gradle plugin that derives ART baseline profiles directly from R8 outputs (`mapping.txt` and
 * shrunk DEX files) in the same release build without running an emulator.
 */
class R8BaselineProfilePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val extension = project.extensions.create(EXTENSION_NAME, R8BaselineProfileExtension::class.java)

        project.plugins.withId("com.android.application") {
            val collectedVariants = ArrayList<VariantHook>()
            val androidComponents = project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)

            androidComponents.onVariants { variant: ApplicationVariant ->
                if (variant.isMinifyEnabled) {
                    collectedVariants.add(
                        VariantHook(
                            name = variant.name,
                            namespace = variant.namespace,
                            artifacts = variant.artifacts,
                        ),
                    )
                }
            }

            // Registered inside plugins.withId("com.android.application") so this afterEvaluate runs
            // strictly after AGP's BasePlugin.createTasks (where ExpandArtProfileWildcardsTask and
            // R8Task wire R8_ART_PROFILE).
            project.afterEvaluate {
                if (!extension.enabled.get()) return@afterEvaluate
                val allowedVariants = extension.variantNames.get()

                for (hook in collectedVariants) {
                    if (allowedVariants.isNotEmpty() && hook.name !in allowedVariants) {
                        continue
                    }
                    wireVariantTask(project, extension, hook)
                }
            }
        }
    }

    private fun wireVariantTask(
        project: Project,
        extension: R8BaselineProfileExtension,
        hook: VariantHook,
    ) {
        val artifactsImpl = hook.artifacts as? ArtifactsImpl
            ?: throw GradleException(
                "info.chikoski.r8-baseline-profile requires AGP's ArtifactsImpl for variant '${hook.name}', " +
                    "found ${hook.artifacts::class.java.name}. Verify Android Gradle Plugin compatibility.",
            )

        val capitalized = hook.name.replaceFirstChar { it.uppercaseChar() }
        val taskName = "generate${capitalized}R8BaselineProfile"

        val effectiveIncludePackages = extension.includePackages
            .zip(extension.includeClasses) { pkgs, classes -> pkgs to classes }
            .zip(hook.namespace) { (pkgs, classes), ns ->
                if (pkgs.isEmpty() && classes.isEmpty()) listOf(ns) else pkgs
            }

        val taskProvider = project.tasks.register(taskName, GenerateR8BaselineProfileTask::class.java) { task ->
            task.group = "build"
            task.description = "Generates an R8-derived ART baseline profile for variant ${hook.name}."
            task.mappingFile.set(artifactsImpl.get(SingleArtifact.OBFUSCATION_MAPPING_FILE))
            task.dexDirectories.from(artifactsImpl.getAll(InternalMultipleArtifactType.DEX))
            task.includePackages.set(effectiveIncludePackages)
            task.includeClasses.set(extension.includeClasses)
            task.excludePackages.set(extension.excludePackages)
            task.excludeClasses.set(extension.excludeClasses)
            task.startupPackages.set(extension.startupPackages)
            task.startupClasses.set(extension.startupClasses)
            task.defaultMethodFlags.set(extension.defaultMethodFlags)
            task.startupMethodFlags.set(extension.startupMethodFlags)
            task.includeLibraryProfiles.set(extension.includeLibraryProfiles)
            task.includeAbstractOrNativeMethods.set(extension.includeAbstractOrNativeMethods)
            task.readableProfileOutput.set(
                project.layout.buildDirectory.file(
                    "outputs/r8-baseline-profile/${hook.name}/baseline-prof-readable.txt",
                ),
            )
        }

        artifactsImpl
            .use(taskProvider)
            .wiredWithFiles(
                GenerateR8BaselineProfileTask::inputArtProfile,
                GenerateR8BaselineProfileTask::outputArtProfile,
            )
            .toTransform(InternalArtifactType.R8_ART_PROFILE)
    }

    private data class VariantHook(
        val name: String,
        val namespace: Provider<String>,
        val artifacts: Any,
    )

    companion object {
        private const val EXTENSION_NAME = "r8BaselineProfile"
    }
}
