package info.chikoski.pixelfray.appfunctions

import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionPermissionRequiredException

internal object AppFunctionExceptionMapper {
    fun toAppFunctionException(error: StillImageError): AppFunctionException = when (error) {
        is StillImageError.InvalidArgument -> AppFunctionInvalidArgumentException(error.message)
        is StillImageError.PermissionDenied -> AppFunctionPermissionRequiredException(error.message)
        is StillImageError.NotFound -> AppFunctionElementNotFoundException(error.message)
        is StillImageError.InternalError -> AppFunctionAppUnknownException(error.message)
    }
}
