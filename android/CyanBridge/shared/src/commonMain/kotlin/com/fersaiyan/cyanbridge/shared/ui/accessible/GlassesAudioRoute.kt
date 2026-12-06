package com.fersaiyan.cyanbridge.shared.ui.accessible

/**
 * Whether the phone has a Bluetooth audio link (microphone and speaker) to the glasses, or null
 * when the platform cannot tell. The app talks to the glasses over BLE by itself, but their audio
 * must be paired once in the phone's Bluetooth settings: without it, questions are recorded by the
 * phone's microphone and answers play on the phone (seen on a new iPhone, 2026-11-29).
 */
expect fun glassesAudioConnected(): Boolean?
