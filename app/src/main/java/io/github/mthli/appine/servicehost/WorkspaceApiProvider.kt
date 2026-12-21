package io.github.mthli.appine.servicehost

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.tamimarafat.porthole.api.WorkspaceApi

/** Exported provider shell for contract version 2 workspace calls and port streams. */
class WorkspaceApiProvider : ContentProvider() {
    private val workspaceApi by lazy { WorkspaceApiHandler(requireNotNull(context)) }

    override fun onCreate(): Boolean = true

    override fun call(
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? {
        if (method !in WorkspaceApiHandler.METHODS) return null
        requireNotNull(context).enforceCallingOrSelfPermission(WorkspaceApi.PERMISSION, null)
        return workspaceApi.call(method, arg, extras, callingPackage)
    }

    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        requireNotNull(context).enforceCallingOrSelfPermission(WorkspaceApi.PERMISSION, null)
        return workspaceApi.openFile(uri, mode, callingPackage)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor = MatrixCursor(emptyArray())

    override fun getType(uri: Uri): String? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri = throw UnsupportedOperationException()

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()
}
