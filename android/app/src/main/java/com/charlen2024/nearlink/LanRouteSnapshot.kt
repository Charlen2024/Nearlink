package com.charlen2024.nearlink

/** A LAN request must still own the same route generation when its socket is registered. */
internal data class LanRouteSnapshot<T>(val endpoint: T, val generation: Long) {
    fun isCurrent(currentEndpoint: T?, currentGeneration: Long): Boolean =
        endpoint == currentEndpoint && generation == currentGeneration
}
