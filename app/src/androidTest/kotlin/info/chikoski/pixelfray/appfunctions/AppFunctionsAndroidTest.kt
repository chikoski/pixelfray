package info.chikoski.pixelfray.appfunctions

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionPermissionRequiredException
import androidx.appfunctions.AppFunctionUriGrant
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class AppFunctionsAndroidTest {
    @Test
    fun uriImageDecoderRejectsNonContentScheme() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            UriImageDecoder.decodeContentUri(context, Uri.parse("file:///tmp/sample.png"))
            fail("Expected InvalidArgument for file:// URI")
        } catch (e: StillImageException) {
            assertTrue(e.error is StillImageError.InvalidArgument)
        }
    }

    @Test
    fun outputStorePersistsAndResolvesReadableContentUriAndDecodesPng() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            setPixel(0, 0, android.graphics.Color.argb(128, 255, 0, 0))
            setPixel(1, 0, android.graphics.Color.argb(255, 0, 255, 0))
        }
        val stream = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        bitmap.recycle()
        val pngBytes = stream.toByteArray()

        val stored = AppFunctionOutputStore.persistOutputPng(
            context = context,
            pngBytes = pngBytes,
            saveToGallery = false,
        )
        assertNull(stored.galleryUri)
        assertEquals("content", stored.outputUri.scheme)
        assertEquals("${context.packageName}.appfunctions.fileprovider", stored.outputUri.authority)

        val readBack = context.contentResolver.openInputStream(stored.outputUri)?.use { it.readBytes() }
        assertNotNull(readBack)
        assertTrue(readBack!!.contentEquals(pngBytes))

        val decoded = UriImageDecoder.decodeContentUri(context, stored.outputUri)
        assertEquals(4, decoded.width)
        assertEquals(4, decoded.height)
        assertEquals(4 * 4 * 4, decoded.rgbaBytes.size)
        assertEquals(128, decoded.rgbaBytes[3].toInt() and 0xFF)
    }

    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun kspGeneratedFactoriesRoundTripOmittedSeedAsNullAndUriGrant() {
        val inputUri = Uri.parse("content://info.chikoski.pixelfray.appfunctions.fileprovider/appfunctions/in.png")
        val applyFactory = `$ApplyGlitchParamsFactory`()
        val serializedApply = applyFactory.toAppFunctionData(
            spec = null,
            appFunctionSerializable = ApplyGlitchParams(imageUri = inputUri),
        )
        val restoredApply = applyFactory.fromAppFunctionData(serializedApply)
        assertNull(restoredApply.seed)
        val resolved = RecipeResolution.resolve(
            presetId = restoredApply.presetId,
            recipeYaml = restoredApply.recipeYaml,
            seed = restoredApply.seed ?: BasePixelfrayAppFunctionService.DEFAULT_SEED,
        )
        assertEquals(42uL, resolved.seed)

        val maskedFactory = `$ApplyMaskedGlitchParamsFactory`()
        val serializedMasked = maskedFactory.toAppFunctionData(
            spec = null,
            appFunctionSerializable = ApplyMaskedGlitchParams(
                baseImageUri = inputUri,
                maskImageUri = inputUri,
            ),
        )
        val restoredMasked = maskedFactory.fromAppFunctionData(serializedMasked)
        assertNull(restoredMasked.seed)

        val resultFactory = `$GlitchImageResultFactory`()
        val grant = AppFunctionUriGrant(uri = inputUri, modeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val resultData = resultFactory.toAppFunctionData(
            spec = null,
            appFunctionSerializable = GlitchImageResult(
                outputImageUri = inputUri,
                uriGrant = grant,
                width = 16,
                height = 16,
                processingTimeMs = 12L,
            ),
        )
        val visited = mutableListOf<AppFunctionUriGrant>()
        resultData.visitAppFunctionUriGrants {
            visited.add(it)
        }
        assertEquals(1, visited.size)
        assertEquals(inputUri, visited.first().uri)
        val restoredResult = resultFactory.fromAppFunctionData(resultData)
        assertEquals(inputUri, restoredResult.outputImageUri)
        assertEquals(inputUri, restoredResult.uriGrant.uri)
    }

    @Test
    fun mapStillImageExceptionMapsEveryErrorVariant() {
        assertTrue(
            AppFunctionExceptionMapper.toAppFunctionException(
                StillImageError.InvalidArgument("bad"),
            ) is AppFunctionInvalidArgumentException,
        )
        assertTrue(
            AppFunctionExceptionMapper.toAppFunctionException(
                StillImageError.PermissionDenied("denied"),
            ) is AppFunctionPermissionRequiredException,
        )
        assertTrue(
            AppFunctionExceptionMapper.toAppFunctionException(
                StillImageError.NotFound("missing"),
            ) is AppFunctionElementNotFoundException,
        )
        assertTrue(
            AppFunctionExceptionMapper.toAppFunctionException(
                StillImageError.InternalError("boom"),
            ) is AppFunctionAppUnknownException,
        )
    }
}
