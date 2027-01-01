package com.esmpfun.antidupe.api.model;

/**
 * Protections that block dupes before they happen. New ones may be added later, so keep a
 * {@code default} branch.
 *
 * @since API level 1
 */
public enum Protection {
    /** Piston pushing a rail off its block. */
    RAIL_DUPER,
    /** Piston pushing a carpet off its block. */
    CARPET_DUPER,
    /** Piston moving TNT. */
    TNT_DUPER,
    /** Falling block such as sand or gravel entering a portal. */
    GRAVITY_DUPER,
    /** Menu left open after its container or mount disappeared. */
    CONTAINER_DESYNC,
    /** Action sent while hiding an open server menu. */
    HIDDEN_MENU,
    /** Drops from a block placement another plugin cancelled. */
    REVERTED_PLACEMENT,
    /** Action sent after the player already left the server. */
    DISCONNECT,
    /** Liquid flowing into disarmed tripwire to copy string. */
    STRING_DUPER
}
