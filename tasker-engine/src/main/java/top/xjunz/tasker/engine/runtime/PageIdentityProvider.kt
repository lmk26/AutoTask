/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.runtime

/**
 * Supplies the identity of the page currently shown, for applets that need to know when the user
 * has moved on (e.g. [top.xjunz.tasker.engine.applet.base.OncePerPage]).
 *
 * The engine module cannot see the service layer, so the app installs an implementation at
 * startup. Before it is installed — or on a device where the page cannot be determined —
 * [currentPage] returns `null`, and callers must degrade gracefully rather than skip work.
 *
 * @author chenyubo10665 2026/11/06
 */
object PageIdentityProvider {

    /**
     * @return something stable and comparable for the current page (e.g.
     *         `"package/activity"`), or `null` when unknown.
     */
    var currentPage: () -> String? = { null }
}
