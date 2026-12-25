/*
 * Copyright (c) 2022  Gaurav Ujjwal.
 *
 * SPDX-License-Identifier:  GPL-3.0-or-later
 *
 * See COPYING.txt for more details.
 */

#ifndef AVNC_CLIENTEX_H
#define AVNC_CLIENTEX_H

#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include "Cursor.h"

/**
 * We attach some additional data to every rfbClient.
 * ClientEx is used as wrapper for this data.
 */
struct ClientEx {
    // Reference to managed `VncClient`
    jobject managedClient;

    // Although frame width & height are maintained in rfbClient, those values
    // are modified before our MallocFrameBuffer callback is triggered, and
    // we cannot protect them with a mutex. So we maintain the framebuffer
    // size here, protected with fbMutex.
    int fbRealWidth;
    int fbRealHeight;

    // Cursor data used for client-side cursor rendering
    Cursor *cursor;

    // Renderer-owned snapshot used to upload a coherent frame without blocking the receiver on GL.
    uint8_t *uploadBuffer;
    size_t uploadBufferSize;

    // Bounding box of framebuffer pixels modified since the last texture upload.
    int dirtyX;
    int dirtyY;
    int dirtyWidth;
    int dirtyHeight;

    // Dimensions of the texture currently allocated by the renderer.
    int glUploadWidth;
    int glUploadHeight;

    // Desktop resize requested before the server sent its ExtendedDesktopSize metadata.
    int pendingDesktopWidth;
    int pendingDesktopHeight;

    // Recursive because libvncclient callbacks re-enter while the receiver lock is held.
    MUTEX(mutex);
};

const int ClientExTag = 1;

ClientEx *getClientExtension(rfbClient *client) {
    return (ClientEx *) rfbClientGetClientData(client, (void *) &ClientExTag);
}

void setClientExtension(rfbClient *client, ClientEx *ex) {
    rfbClientSetClientData(client, (void *) &ClientExTag, ex);
}

/**
 * Returns reference to managed `VncClient` associated with given rfbClient.
 */
jobject getManagedClient(rfbClient *client) {
    return getClientExtension(client)->managedClient;
}

/**
 * Associate given rfbClient & managed `VncClient`.
 */
void setManagedClient(rfbClient *client, jobject managedClient) {
    getClientExtension(client)->managedClient = managedClient;
}

/**
 * Create new ClientEx and assign it to given client.
 */
ClientEx *assignClientExtension(rfbClient *client) {
    auto ex = (ClientEx *) malloc(sizeof(ClientEx));
    if (ex) {
        pthread_mutexattr_t attr;
        pthread_mutexattr_init(&attr);
        pthread_mutexattr_settype(&attr, PTHREAD_MUTEX_RECURSIVE);
        pthread_mutex_init(&ex->mutex, &attr);
        pthread_mutexattr_destroy(&attr);
        ex->cursor = nullptr;
        ex->uploadBuffer = nullptr;
        ex->uploadBufferSize = 0;
        ex->dirtyX = 0;
        ex->dirtyY = 0;
        ex->dirtyWidth = 0;
        ex->dirtyHeight = 0;
        ex->glUploadWidth = 0;
        ex->glUploadHeight = 0;
        ex->pendingDesktopWidth = 0;
        ex->pendingDesktopHeight = 0;
        setClientExtension(client, ex);
    }
    return ex;
}

/**
 * Free all resources related to client extension.
 */
void freeClientExtension(rfbClient *client) {
    auto ex = getClientExtension(client);
    if (ex) {
        TINI_MUTEX(ex->mutex);
        freeCursor(ex->cursor);
        free(ex->uploadBuffer);
        free(ex);
        setClientExtension(client, nullptr);
    }
}

#endif //AVNC_CLIENTEX_H
