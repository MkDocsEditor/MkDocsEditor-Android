/*
 * Copyright (c) 2018 Markus Ressel
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
 * documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons
 * to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
 * Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
 * NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package de.markusressel.mkdocsrestclient.document

import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocsrestclient.RequestKind
import com.github.kittinunf.result.Result

/**
 * Created by Markus on 03.06.2018.
 */
interface DocumentApi {

    /**
     * Get a Document description
     */
    suspend fun getDocument(id: String): Result<DocumentModel, FuelError>

    /**
     * Get the actual content data of a Document
     *
     * @param kind how long to wait for the server: a print waits less, it has the stored copy
     */
    suspend fun getDocumentContent(id: String, kind: RequestKind = RequestKind.Quick): Result<String, FuelError>

    /**
     * Create a new document without any content
     */
    suspend fun createDocument(parentId: String, name: String): Result<DocumentModel, FuelError>

    /**
     * Rename a document
     *
     * @param id document id
     * @param name new document name
     */
    suspend fun renameDocument(id: String, name: String): Result<DocumentModel, FuelError>

    /**
     * Delete an existing document
     */
    /**
     * @param force also while clients are connected to it, without it the server answers 409
     */
    suspend fun deleteDocument(id: String, force: Boolean = false): Result<String, FuelError>

}