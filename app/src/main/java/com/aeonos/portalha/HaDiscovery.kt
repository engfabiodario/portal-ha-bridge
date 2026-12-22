package com.aeonos.portalha

object HaDiscovery {

    // ── Screen switch ─────────────────────────────────────────────────────────

    fun discoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_screen/config"

    fun stateTopic(deviceId: String) = "portal/$deviceId/screen/state"
    fun commandTopic(deviceId: String) = "portal/$deviceId/screen/command"

    fun configPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Screen","unique_id":"${deviceId}_screen","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${stateTopic(deviceId)}","command_topic":"${commandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF"}"""
    }

    // ── Light sensor ──────────────────────────────────────────────────────────

    fun lightDiscoveryTopic(deviceId: String) =
        "homeassistant/sensor/${deviceId}_light/config"

    fun lightStateTopic(deviceId: String) = "portal/$deviceId/sensor/light"

    fun lightConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Ambient Light","unique_id":"${deviceId}_light","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${lightStateTopic(deviceId)}","device_class":"illuminance","unit_of_measurement":"lx","state_class":"measurement"}"""
    }

    // ── Ambient temperature sensor (Portal+ only; absent on Portal/Mini) ──────

    fun tempDiscoveryTopic(deviceId: String) =
        "homeassistant/sensor/${deviceId}_temperature/config"

    fun tempStateTopic(deviceId: String) = "portal/$deviceId/sensor/temperature"

    fun tempConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Temperature","unique_id":"${deviceId}_temperature","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${tempStateTopic(deviceId)}","device_class":"temperature","unit_of_measurement":"°C","state_class":"measurement"}"""
    }

    // Calibration offset for the temperature sensor (HA number).
    fun tempOffsetDiscoveryTopic(deviceId: String) =
        "homeassistant/number/${deviceId}_temp_offset/config"

    fun tempOffsetStateTopic(deviceId: String) = "portal/$deviceId/sensor/temp_offset/state"
    fun tempOffsetCommandTopic(deviceId: String) = "portal/$deviceId/sensor/temp_offset/set"

    fun tempOffsetConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Temperature Offset","unique_id":"${deviceId}_temp_offset","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${tempOffsetStateTopic(deviceId)}","command_topic":"${tempOffsetCommandTopic(deviceId)}","min":-20,"max":20,"step":0.5,"mode":"box","unit_of_measurement":"°C","icon":"mdi:thermometer-plus","entity_category":"config"}"""
    }

    // HA long-lived token, settable FROM Home Assistant (so it never has to be typed
    // on the Portal). A `text` entity in password mode; NO state_topic, so the token
    // is optimistic-only and never echoed back / retained on the broker. The app
    // stores whatever HA publishes to the command topic into Prefs.haToken.
    fun haTokenDiscoveryTopic(deviceId: String) =
        "homeassistant/text/${deviceId}_hatoken/config"

    fun haTokenCommandTopic(deviceId: String) = "portal/$deviceId/config/hatoken/set"

    fun haTokenConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"HA Token","unique_id":"${deviceId}_hatoken","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${haTokenCommandTopic(deviceId)}","mode":"password","max":255,"icon":"mdi:key","entity_category":"config"}"""
    }

    // The dashboard the kiosk opens on, as a path on the Home Assistant at haUrl
    // ("/dashboard-kitchen"; empty = haUrl as-is). Unlike the token this is not a secret, so it
    // has a retained state topic and HA always shows what the Portal really uses.
    fun dashboardPathDiscoveryTopic(deviceId: String) =
        "homeassistant/text/${deviceId}_dashboard_path/config"

    fun dashboardPathStateTopic(deviceId: String) = "portal/$deviceId/config/dashboard_path/state"
    fun dashboardPathCommandTopic(deviceId: String) = "portal/$deviceId/config/dashboard_path/set"

    fun dashboardPathConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Dashboard Path","unique_id":"${deviceId}_dashboard_path","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${dashboardPathStateTopic(deviceId)}","command_topic":"${dashboardPathCommandTopic(deviceId)}","mode":"text","min":0,"max":255,"icon":"mdi:view-dashboard","entity_category":"config"}"""
    }

    // ── Accelerometer ─────────────────────────────────────────────────────────

    fun accelDiscoveryTopic(deviceId: String, axis: String) =
        "homeassistant/sensor/${deviceId}_accel_$axis/config"

    fun accelStateTopic(deviceId: String) = "portal/$deviceId/sensor/accelerometer"

    fun accelConfigPayload(deviceId: String, deviceName: String, axis: String): String {
        val name = deviceName.escape()
        return """{"name":"Accel ${axis.uppercase()}","unique_id":"${deviceId}_accel_$axis","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${accelStateTopic(deviceId)}","value_template":"{{ value_json.$axis }}","unit_of_measurement":"m/s²","state_class":"measurement"}"""
    }

    // ── RGB light sensor (Portal custom type 65537) ───────────────────────────

    fun rgbDiscoveryTopic(deviceId: String, channel: String) =
        "homeassistant/sensor/${deviceId}_rgb_$channel/config"

    fun rgbStateTopic(deviceId: String) = "portal/$deviceId/sensor/rgb"

    // Guarded template: an older build (or a dark-room NaN/Infinity reading) could publish a payload
    // that isn't valid JSON for HA's parser -> "'value_json' is undefined" every ~30 s all night.
    // Valid JSON = unchanged behaviour; anything else keeps the last numeric state.
    fun rgbConfigPayload(deviceId: String, deviceName: String, channel: String): String {
        val name = deviceName.escape()
        val label = channel.uppercase()
        return """{"name":"Light $label","unique_id":"${deviceId}_rgb_$channel","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${rgbStateTopic(deviceId)}","value_template":"{{ value_json.$channel if value_json is defined else (this.state if is_number(this.state) else none) }}","unit_of_measurement":"lx","state_class":"measurement","icon":"mdi:palette"}"""
    }

    // ── Tap / slap direction ──────────────────────────────────────────────────

    // Portal+ 2nd gen ("cipher") has a screen-mounted accelerometer, so this
    // gesture reads as a tilt, not a tap — relabel the entities on that model.
    private val isTiltModel = android.os.Build.DEVICE.equals("cipher", true)
    private val tapLabel = if (isTiltModel) "Tilt" else "Tap"
    private val tapIcon = if (isTiltModel) "mdi:axis-arrow" else "mdi:gesture-tap"
    private val tapSensIcon = if (isTiltModel) "mdi:axis-arrow" else "mdi:hand-tap"

    fun tapDiscoveryTopic(deviceId: String) =
        "homeassistant/sensor/${deviceId}_tap/config"

    fun tapStateTopic(deviceId: String) = "portal/$deviceId/event/tap"

    fun tapConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"$tapLabel","unique_id":"${deviceId}_tap","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${tapStateTopic(deviceId)}","icon":"$tapIcon"}"""
    }

    // ── Tap sensitivity number (slider) ───────────────────────────────────────

    fun sensitivityDiscoveryTopic(deviceId: String) =
        "homeassistant/number/${deviceId}_tap_sensitivity/config"

    fun sensitivityStateTopic(deviceId: String) = "portal/$deviceId/tap/sensitivity/state"
    fun sensitivityCommandTopic(deviceId: String) = "portal/$deviceId/tap/sensitivity/set"

    fun sensitivityConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"$tapLabel Sensitivity","unique_id":"${deviceId}_tap_sensitivity","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${sensitivityStateTopic(deviceId)}","command_topic":"${sensitivityCommandTopic(deviceId)}","min":2.0,"max":15.0,"step":0.5,"mode":"slider","icon":"$tapSensIcon"}"""
    }

    // ── Double knock (event entity) ───────────────────────────────────────────
    // Two knocks on the frame 150-800 ms apart, then 5 s of cooldown; ignored when the screen was
    // touched around them. Uses the Tap Sensitivity threshold. Payload:
    // {"event_type":"double_knock","gap_ms":N}. Never retained - an event replayed at every
    // reconnect would fire automations.

    fun knockDiscoveryTopic(deviceId: String) =
        "homeassistant/event/${deviceId}_knock/config"

    fun knockStateTopic(deviceId: String) = "portal/$deviceId/event/knock"

    fun knockConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Knock","unique_id":"${deviceId}_knock","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${knockStateTopic(deviceId)}","event_types":["double_knock"],"icon":"mdi:gesture-double-tap"}"""
    }

    // ── Sound level sensor ────────────────────────────────────────────────────

    fun soundDiscoveryTopic(deviceId: String) =
        "homeassistant/sensor/${deviceId}_sound/config"

    fun soundStateTopic(deviceId: String) = "portal/$deviceId/sensor/sound"

    fun soundConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Sound Level","unique_id":"${deviceId}_sound","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${soundStateTopic(deviceId)}","unit_of_measurement":"%","state_class":"measurement","icon":"mdi:microphone"}"""
    }

    // ── Mic mute switch ───────────────────────────────────────────────────────

    fun micMuteDiscoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_mic_mute/config"

    fun micMuteStateTopic(deviceId: String) = "portal/$deviceId/mic/mute/state"
    fun micMuteCommandTopic(deviceId: String) = "portal/$deviceId/mic/mute/set"

    fun micMuteConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Mic Mute","unique_id":"${deviceId}_mic_mute","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${micMuteStateTopic(deviceId)}","command_topic":"${micMuteCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:microphone-off"}"""
    }

    // ── Music-speaker (DLNA) switch + now-playing overlay switch ────────────────

    fun dlnaDiscoveryTopic(deviceId: String) = "homeassistant/switch/${deviceId}_dlna/config"
    fun dlnaStateTopic(deviceId: String) = "portal/$deviceId/dlna/state"
    fun dlnaCommandTopic(deviceId: String) = "portal/$deviceId/dlna/set"

    fun dlnaConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Music Speaker","unique_id":"${deviceId}_dlna","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${dlnaStateTopic(deviceId)}","command_topic":"${dlnaCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:cast-audio","entity_category":"config"}"""
    }

    fun sendspinDiscoveryTopic(deviceId: String) = "homeassistant/switch/${deviceId}_sendspin/config"
    fun sendspinStateTopic(deviceId: String) = "portal/$deviceId/sendspin/state"
    fun sendspinCommandTopic(deviceId: String) = "portal/$deviceId/sendspin/set"

    fun sendspinConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.ifBlank { "Portal" }
        return """{"name":"Synced Speaker","unique_id":"${deviceId}_sendspin","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${sendspinStateTopic(deviceId)}","command_topic":"${sendspinCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:speaker-multiple","entity_category":"config"}"""
    }

    fun npOverlayDiscoveryTopic(deviceId: String) = "homeassistant/switch/${deviceId}_np_overlay/config"
    fun npOverlayStateTopic(deviceId: String) = "portal/$deviceId/npoverlay/state"
    fun npOverlayCommandTopic(deviceId: String) = "portal/$deviceId/npoverlay/set"

    fun npOverlayConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Now Playing Screen","unique_id":"${deviceId}_np_overlay","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${npOverlayStateTopic(deviceId)}","command_topic":"${npOverlayCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:playlist-play","entity_category":"config"}"""
    }

    // ── Ava keep-alive switch (Android 10, see AvaKeepAlive) ──────────────────

    fun avaKeepAliveDiscoveryTopic(deviceId: String) = "homeassistant/switch/${deviceId}_ava_keepalive/config"
    fun avaKeepAliveStateTopic(deviceId: String) = "portal/$deviceId/avakeepalive/state"
    fun avaKeepAliveCommandTopic(deviceId: String) = "portal/$deviceId/avakeepalive/set"

    fun avaKeepAliveConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Ava Keep-Alive","unique_id":"${deviceId}_ava_keepalive","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${avaKeepAliveStateTopic(deviceId)}","command_topic":"${avaKeepAliveCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:microphone-message","entity_category":"config"}"""
    }

    // ── Self heal: switch + status sensor (see SelfHeal) ──────────────────────

    fun selfHealSwitchDiscoveryTopic(deviceId: String) = "homeassistant/switch/${deviceId}_self_heal/config"
    fun selfHealSwitchStateTopic(deviceId: String) = "portal/$deviceId/selfheal/switch"
    fun selfHealCommandTopic(deviceId: String) = "portal/$deviceId/selfheal/set"
    fun selfHealSensorDiscoveryTopic(deviceId: String) = "homeassistant/sensor/${deviceId}_self_heal/config"
    fun selfHealStateTopic(deviceId: String) = "portal/$deviceId/selfheal/state"
    fun selfHealAttributesTopic(deviceId: String) = "portal/$deviceId/selfheal/attributes"

    fun selfHealSwitchConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Self Heal","unique_id":"${deviceId}_self_heal","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${selfHealSwitchStateTopic(deviceId)}","command_topic":"${selfHealCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:medical-bag","entity_category":"config"}"""
    }

    fun selfHealSensorConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Self Heal","unique_id":"${deviceId}_self_heal_status","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${selfHealStateTopic(deviceId)}","json_attributes_topic":"${selfHealAttributesTopic(deviceId)}","icon":"mdi:heart-pulse","entity_category":"diagnostic"}"""
    }

    // ── Volume number (slider) ────────────────────────────────────────────────

    fun volumeDiscoveryTopic(deviceId: String) =
        "homeassistant/number/${deviceId}_volume/config"

    fun volumeStateTopic(deviceId: String) = "portal/$deviceId/audio/volume/state"
    fun volumeCommandTopic(deviceId: String) = "portal/$deviceId/audio/volume/set"

    fun volumeConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Volume","unique_id":"${deviceId}_volume","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${volumeStateTopic(deviceId)}","command_topic":"${volumeCommandTopic(deviceId)}","min":0,"max":100,"step":1,"mode":"slider","icon":"mdi:volume-high"}"""
    }

    // ── Sound buttons (doorbell / alert tones) ────────────────────────────────

    fun soundCommandTopic(deviceId: String) = "portal/$deviceId/sound/play"

    fun doorbellDiscoveryTopic(deviceId: String) =
        "homeassistant/button/${deviceId}_doorbell/config"

    fun alertDiscoveryTopic(deviceId: String) =
        "homeassistant/button/${deviceId}_alert/config"

    fun doorbellConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Doorbell","unique_id":"${deviceId}_doorbell","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${soundCommandTopic(deviceId)}","payload_press":"doorbell","icon":"mdi:bell-ring"}"""
    }

    fun alertConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Alert","unique_id":"${deviceId}_alert","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${soundCommandTopic(deviceId)}","payload_press":"alert","icon":"mdi:alert"}"""
    }

    // ── In-call sensor + Show Dashboard button ────────────────────────────────
    // "In Call" = a live Meta call (Messenger/WhatsApp) on this Portal. "Show
    // Dashboard" brings the HA dashboard to the front — during a call the call
    // keeps running in a floating picture-in-picture window over it.

    fun inCallDiscoveryTopic(deviceId: String) =
        "homeassistant/binary_sensor/${deviceId}_in_call/config"

    fun inCallStateTopic(deviceId: String) = "portal/$deviceId/in_call/state"

    fun inCallConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"In Call","unique_id":"${deviceId}_in_call","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${inCallStateTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","icon":"mdi:phone-in-talk"}"""
    }

    fun showDashboardCommandTopic(deviceId: String) = "portal/$deviceId/show_dashboard"

    fun showDashboardDiscoveryTopic(deviceId: String) =
        "homeassistant/button/${deviceId}_show_dashboard/config"

    fun showDashboardConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Show Dashboard","unique_id":"${deviceId}_show_dashboard","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${showDashboardCommandTopic(deviceId)}","payload_press":"show","icon":"mdi:monitor-dashboard"}"""
    }

    // ── YouTube (TvAppActivity standalone) ─────────────────────────────────────
    // Buttons "YouTube" (open) and "YouTube Close" share one command topic; the binary sensor
    // "YouTube" = the YouTube screen is showing (attributes: mode standalone|cast, playing, video).
    // Not camera-related; left unexposed to voice like every Bridge entity (expose-new is off).

    fun youtubeCommandTopic(deviceId: String) = "portal/$deviceId/youtube/set"
    fun youtubeStateTopic(deviceId: String) = "portal/$deviceId/youtube/state"
    fun youtubeAttributesTopic(deviceId: String) = "portal/$deviceId/youtube/attributes"

    fun youtubeOpenDiscoveryTopic(deviceId: String) = "homeassistant/button/${deviceId}_youtube/config"
    fun youtubeCloseDiscoveryTopic(deviceId: String) = "homeassistant/button/${deviceId}_youtube_close/config"
    fun youtubeSensorDiscoveryTopic(deviceId: String) = "homeassistant/binary_sensor/${deviceId}_youtube/config"

    fun youtubeOpenConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"YouTube","unique_id":"${deviceId}_youtube","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${youtubeCommandTopic(deviceId)}","payload_press":"open","icon":"mdi:youtube"}"""
    }

    fun youtubeCloseConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"YouTube Close","unique_id":"${deviceId}_youtube_close","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${youtubeCommandTopic(deviceId)}","payload_press":"close","icon":"mdi:youtube-tv"}"""
    }

    // Watch together (WatchTogether): one fleet command topic, this Portal's state sensor.
    fun watchStateTopic(deviceId: String) = "portal/$deviceId/watch/state"
    fun watchAttributesTopic(deviceId: String) = "portal/$deviceId/watch/attributes"
    fun watchSensorDiscoveryTopic(deviceId: String) = "homeassistant/sensor/${deviceId}_watch_together/config"
    fun watchSensorConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Watch Together","unique_id":"${deviceId}_watch_together","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${watchStateTopic(deviceId)}","json_attributes_topic":"${watchAttributesTopic(deviceId)}","icon":"mdi:youtube-subscription"}"""
    }

    fun youtubeSensorConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"YouTube","unique_id":"${deviceId}_youtube_showing","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${youtubeStateTopic(deviceId)}","json_attributes_topic":"${youtubeAttributesTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","icon":"mdi:youtube"}"""
    }

    // ── Volume mute switch ────────────────────────────────────────────────────

    fun volumeMuteDiscoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_volume_mute/config"

    fun volumeMuteStateTopic(deviceId: String) = "portal/$deviceId/audio/mute/state"
    fun volumeMuteCommandTopic(deviceId: String) = "portal/$deviceId/audio/mute/set"

    fun volumeMuteConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Volume Mute","unique_id":"${deviceId}_volume_mute","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${volumeMuteStateTopic(deviceId)}","command_topic":"${volumeMuteCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:volume-off"}"""
    }

    // ── Photo screensaver ─────────────────────────────────────────────────────

    fun screensaverDiscoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_screensaver/config"

    fun screensaverStateTopic(deviceId: String) = "portal/$deviceId/screensaver/state"
    fun screensaverCommandTopic(deviceId: String) = "portal/$deviceId/screensaver/set"

    fun screensaverConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Photo Screensaver","unique_id":"${deviceId}_screensaver","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${screensaverStateTopic(deviceId)}","command_topic":"${screensaverCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:image-multiple"}"""
    }

    fun screensaverHoldDiscoveryTopic(deviceId: String) =
        "homeassistant/number/${deviceId}_screensaver_hold/config"

    fun screensaverHoldStateTopic(deviceId: String) = "portal/$deviceId/screensaver/hold/state"
    fun screensaverHoldCommandTopic(deviceId: String) = "portal/$deviceId/screensaver/hold/set"

    fun screensaverHoldConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Screensaver Dismiss Hold","unique_id":"${deviceId}_screensaver_hold","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${screensaverHoldStateTopic(deviceId)}","command_topic":"${screensaverHoldCommandTopic(deviceId)}","min":0,"max":3600,"step":15,"unit_of_measurement":"s","mode":"box","icon":"mdi:timer-pause-outline"}"""
    }

    // Fleet: brightness while the photos are on screen (0 = same as the dashboard) + whether they are.
    fun screensaverBrightnessDiscoveryTopic(deviceId: String) =
        "homeassistant/number/${deviceId}_screensaver_brightness/config"
    fun screensaverBrightnessStateTopic(deviceId: String) = "portal/$deviceId/screensaver/brightness/state"
    fun screensaverBrightnessCommandTopic(deviceId: String) = "portal/$deviceId/screensaver/brightness/set"
    fun screensaverBrightnessConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Photo Brightness","unique_id":"${deviceId}_screensaver_brightness","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${screensaverBrightnessStateTopic(deviceId)}","command_topic":"${screensaverBrightnessCommandTopic(deviceId)}","min":0,"max":100,"step":1,"unit_of_measurement":"%","mode":"slider","entity_category":"config","icon":"mdi:brightness-6"}"""
    }
    fun screensaverShowingDiscoveryTopic(deviceId: String) =
        "homeassistant/binary_sensor/${deviceId}_photos_showing/config"
    fun screensaverShowingStateTopic(deviceId: String) = "portal/$deviceId/screensaver/showing"
    fun screensaverShowingConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Photos Showing","unique_id":"${deviceId}_photos_showing","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${screensaverShowingStateTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","icon":"mdi:image-frame"}"""
    }

    // Fleet 2026-10-13: closes Ava's full-screen overlays (its exported ACTION_EXIT_FULLSCREEN_OVERLAYS) - used by
    // HA after Ava reconnects, to clear the false "allow Home Assistant actions" setup tip (Ava's one-shot probe can
    // be sent before HA subscribes, then the tip stays up). Config category: never on cards, never voice-exposed.
    fun avaOverlaysCloseCommandTopic(deviceId: String) = "portal/$deviceId/ava/overlays/close"

    fun avaOverlaysCloseDiscoveryTopic(deviceId: String) =
        "homeassistant/button/${deviceId}_ava_overlays_close/config"

    fun avaOverlaysCloseConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Close Ava Overlays","unique_id":"${deviceId}_ava_overlays_close","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${avaOverlaysCloseCommandTopic(deviceId)}","payload_press":"close","entity_category":"config","icon":"mdi:close-box-multiple"}"""
    }

    fun screensaverDismissCommandTopic(deviceId: String) = "portal/$deviceId/screensaver/dismiss"

    fun screensaverDismissDiscoveryTopic(deviceId: String) =
        "homeassistant/button/${deviceId}_screensaver_dismiss/config"

    fun screensaverDismissConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Dismiss Screensaver","unique_id":"${deviceId}_screensaver_dismiss","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${screensaverDismissCommandTopic(deviceId)}","payload_press":"dismiss","icon":"mdi:image-off"}"""
    }

    /**
     * Fleet-wide dismiss. NOT per-device: one publish takes the photos down on every Portal at
     * once, which is what a motion-triggered camera pop-up needs — an automation can't be
     * expected to fan out to each panel and stay correct as Portals come and go.
     */
    const val SCREENSAVER_FLEET_DISMISS_TOPIC = "portal/screensaver/dismiss"

    /**
     * A single HA button for the fleet dismiss, so an automation can just press a button instead
     * of hand-writing an mqtt.publish action.
     *
     * ★Every Portal publishes this SAME retained config to the SAME topic with the SAME
     * unique_id, so Home Assistant collapses them into exactly one entity no matter how many
     * Portals are online — and it survives any single Portal being off, because whichever one
     * connects next re-publishes an identical payload. It is deliberately attached to a
     * synthetic "Portal Fleet" device rather than to any real Portal, so it doesn't disappear
     * with a panel and doesn't imply it only affects that one.
     */
    const val FLEET_DEVICE_ID = "portal_fleet"

    fun fleetScreensaverDismissDiscoveryTopic() =
        "homeassistant/button/${FLEET_DEVICE_ID}_screensaver_dismiss/config"

    fun fleetScreensaverDismissConfigPayload(): String =
        """{"name":"Dismiss Screensaver (All Portals)","unique_id":"${FLEET_DEVICE_ID}_screensaver_dismiss","device":{"identifiers":["$FLEET_DEVICE_ID"],"name":"Portal Fleet","model":"Meta Portal","manufacturer":"Meta"},"command_topic":"$SCREENSAVER_FLEET_DISMISS_TOPIC","payload_press":"dismiss","icon":"mdi:image-off-outline"}"""

    // ── Navigate: show any HA page on the Portal ──────────────────────────────
    // Payload: a path ("/home-cameras/front_doorbell"), or JSON
    // {"path":"/x","seconds":180,"dismiss":true}; "home" or "" goes back to the dashboard path.
    // State = the path a navigate is showing, "" while home. See BridgeService.handleNavigateCommand.

    fun navigateCommandTopic(deviceId: String) = "portal/$deviceId/navigate"
    fun navigateStateTopic(deviceId: String) = "portal/$deviceId/navigate/state"

    fun navigateDiscoveryTopic(deviceId: String) =
        "homeassistant/text/${deviceId}_navigate/config"

    fun navigateConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Navigate","unique_id":"${deviceId}_navigate","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${navigateStateTopic(deviceId)}","command_topic":"${navigateCommandTopic(deviceId)}","mode":"text","min":0,"max":255,"icon":"mdi:compass-outline"}"""
    }

    /** Fleet-wide navigate: one publish moves every Portal (same idea as the fleet dismiss). */
    const val NAVIGATE_FLEET_TOPIC = "portal/navigate"

    // Same trick as the fleet dismiss button: identical retained config from every Portal, one
    // entity on the synthetic "Portal Fleet" device. Optimistic (no state): each Portal tracks
    // its own navigation.
    fun fleetNavigateDiscoveryTopic() =
        "homeassistant/text/${FLEET_DEVICE_ID}_navigate/config"

    fun fleetNavigateConfigPayload(): String =
        """{"name":"Navigate (All Portals)","unique_id":"${FLEET_DEVICE_ID}_navigate","device":{"identifiers":["$FLEET_DEVICE_ID"],"name":"Portal Fleet","model":"Meta Portal","manufacturer":"Meta"},"command_topic":"$NAVIGATE_FLEET_TOPIC","mode":"text","min":0,"max":255,"icon":"mdi:compass"}"""

    // ── Screen brightness number (slider) ─────────────────────────────────────

    fun brightnessDiscoveryTopic(deviceId: String) =
        "homeassistant/number/${deviceId}_brightness/config"

    fun brightnessStateTopic(deviceId: String) = "portal/$deviceId/display/brightness/state"
    fun brightnessCommandTopic(deviceId: String) = "portal/$deviceId/display/brightness/set"

    fun brightnessConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Brightness","unique_id":"${deviceId}_brightness","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${brightnessStateTopic(deviceId)}","command_topic":"${brightnessCommandTopic(deviceId)}","min":0,"max":100,"step":1,"mode":"slider","icon":"mdi:brightness-6"}"""
    }

    // ── Camera switch ─────────────────────────────────────────────────────────

    fun cameraDiscoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_camera/config"

    fun cameraStateTopic(deviceId: String) = "portal/$deviceId/camera/state"
    fun cameraCommandTopic(deviceId: String) = "portal/$deviceId/camera/set"

    fun cameraConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Camera","unique_id":"${deviceId}_camera","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${cameraStateTopic(deviceId)}","command_topic":"${cameraCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:camera"}"""
    }

    // ── Motion detection enable switch ────────────────────────────────────────

    fun motionEnableDiscoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_motion_enable/config"

    fun motionEnableStateTopic(deviceId: String) = "portal/$deviceId/motion_enable/state"
    fun motionEnableCommandTopic(deviceId: String) = "portal/$deviceId/motion_enable/set"

    fun motionEnableConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Motion Detection","unique_id":"${deviceId}_motion_enable","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${motionEnableStateTopic(deviceId)}","command_topic":"${motionEnableCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:motion-sensor"}"""
    }

    // ── Camera streaming enable switch ────────────────────────────────────────

    fun streamEnableDiscoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_stream_enable/config"

    fun streamEnableStateTopic(deviceId: String) = "portal/$deviceId/stream_enable/state"
    fun streamEnableCommandTopic(deviceId: String) = "portal/$deviceId/stream_enable/set"

    fun streamEnableConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Camera Streaming","unique_id":"${deviceId}_stream_enable","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${streamEnableStateTopic(deviceId)}","command_topic":"${streamEnableCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:video"}"""
    }

    // ── Motion binary sensor ──────────────────────────────────────────────────

    fun motionDiscoveryTopic(deviceId: String) =
        "homeassistant/binary_sensor/${deviceId}_motion/config"

    fun motionStateTopic(deviceId: String) = "portal/$deviceId/camera/motion"

    fun motionConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Motion","unique_id":"${deviceId}_motion","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${motionStateTopic(deviceId)}","device_class":"motion","payload_on":"ON","payload_off":"OFF"}"""
    }

    // ── Motion sensitivity number (slider) ────────────────────────────────────

    fun motionSensitivityDiscoveryTopic(deviceId: String) =
        "homeassistant/number/${deviceId}_motion_sensitivity/config"

    fun motionSensitivityStateTopic(deviceId: String) =
        "portal/$deviceId/camera/motion_sensitivity/state"

    fun motionSensitivityCommandTopic(deviceId: String) =
        "portal/$deviceId/camera/motion_sensitivity/set"

    fun motionSensitivityConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Motion Sensitivity","unique_id":"${deviceId}_motion_sensitivity","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${motionSensitivityStateTopic(deviceId)}","command_topic":"${motionSensitivityCommandTopic(deviceId)}","min":1,"max":100,"step":1,"mode":"slider","icon":"mdi:motion-sensor"}"""
    }

    // Topics to clear when motion detection is disabled
    fun motionEntityTopics(deviceId: String) = listOf(
        motionDiscoveryTopic(deviceId),
        motionSensitivityDiscoveryTopic(deviceId)
    )

    // ── Portal presence binary sensor ─────────────────────────────────────────

    fun presenceDiscoveryTopic(deviceId: String) =
        "homeassistant/binary_sensor/${deviceId}_presence/config"

    fun presenceStateTopic(deviceId: String) = "portal/$deviceId/presence/state"

    fun presenceConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Portal Presence","unique_id":"${deviceId}_presence","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${presenceStateTopic(deviceId)}","device_class":"occupancy","payload_on":"ON","payload_off":"OFF"}"""
    }

    // ── Presence detection enable switch ──────────────────────────────────────

    fun presenceEnableDiscoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_presence_enable/config"

    fun presenceEnableStateTopic(deviceId: String) = "portal/$deviceId/presence_enable/state"
    fun presenceEnableCommandTopic(deviceId: String) = "portal/$deviceId/presence_enable/set"

    fun presenceEnableConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Presence Detection","unique_id":"${deviceId}_presence_enable","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${presenceEnableStateTopic(deviceId)}","command_topic":"${presenceEnableCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:account-eye"}"""
    }

    // ── Screen-off timer enable switch ────────────────────────────────────────

    fun screenTimeoutDiscoveryTopic(deviceId: String) =
        "homeassistant/switch/${deviceId}_screen_timeout/config"

    fun screenTimeoutStateTopic(deviceId: String) = "portal/$deviceId/screen_timeout/state"
    fun screenTimeoutCommandTopic(deviceId: String) = "portal/$deviceId/screen_timeout/set"

    fun screenTimeoutConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Screen Timeout","unique_id":"${deviceId}_screen_timeout","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${screenTimeoutStateTopic(deviceId)}","command_topic":"${screenTimeoutCommandTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","state_on":"ON","state_off":"OFF","icon":"mdi:timer-off"}"""
    }

    // ── Screen-off timer minutes number ───────────────────────────────────────

    fun screenTimeoutMinsDiscoveryTopic(deviceId: String) =
        "homeassistant/number/${deviceId}_screen_timeout_mins/config"

    fun screenTimeoutMinsStateTopic(deviceId: String) = "portal/$deviceId/screen_timeout_mins/state"
    fun screenTimeoutMinsCommandTopic(deviceId: String) = "portal/$deviceId/screen_timeout_mins/set"

    fun screenTimeoutMinsConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Screen Timeout Minutes","unique_id":"${deviceId}_screen_timeout_mins","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${screenTimeoutMinsStateTopic(deviceId)}","command_topic":"${screenTimeoutMinsCommandTopic(deviceId)}","min":1,"max":240,"step":1,"mode":"box","unit_of_measurement":"min","icon":"mdi:timer-cog"}"""
    }

    // ── IP address sensor (diagnostic) ────────────────────────────────────────

    fun ipDiscoveryTopic(deviceId: String) =
        "homeassistant/sensor/${deviceId}_ip/config"

    fun ipStateTopic(deviceId: String) = "portal/$deviceId/sensor/ip"

    fun ipConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"IP Address","unique_id":"${deviceId}_ip","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${ipStateTopic(deviceId)}","icon":"mdi:ip-network","entity_category":"diagnostic"}"""
    }

    // ── Wi-Fi signal sensor (diagnostic, fleet 2026-10-21) ──────────────────────
    // RSSI of the current Wi-Fi link in dBm; device_class signal_strength on this device is what
    // Spatial Context shows on the Portal -> Deco line. Published on change >= 3 dB or every 10 min.

    fun wifiSignalDiscoveryTopic(deviceId: String) =
        "homeassistant/sensor/${deviceId}_wifi_signal/config"

    fun wifiSignalStateTopic(deviceId: String) = "portal/$deviceId/sensor/wifi_signal"

    fun wifiSignalConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Wi-Fi Signal","unique_id":"${deviceId}_wifi_signal","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${wifiSignalStateTopic(deviceId)}","device_class":"signal_strength","unit_of_measurement":"dBm","state_class":"measurement","entity_category":"diagnostic"}"""
    }

    // ── Desktop mode (fleet 2026-10-22) ─────────────────────────────────────────
    // "Show Desktop" / "Back to Dashboard" buttons (one command topic ON/OFF), binary sensor "Desktop Mode"
    // (ON = the launcher is in front on purpose, camera paused; attributes since / ends_at / last_end_reason)
    // and the config number "Desktop Minutes" (auto-return). default_entity_id keeps <slug>_... ids.
    // Never voice-exposed ('desktop' is on the voice-unsafe word lists).

    fun desktopCommandTopic(deviceId: String) = "portal/$deviceId/desktop/set"
    fun desktopStateTopic(deviceId: String) = "portal/$deviceId/desktop/state"
    fun desktopAttributesTopic(deviceId: String) = "portal/$deviceId/desktop/attributes"
    fun desktopMinutesStateTopic(deviceId: String) = "portal/$deviceId/desktop/minutes/state"
    fun desktopMinutesCommandTopic(deviceId: String) = "portal/$deviceId/desktop/minutes/set"

    fun desktopShowDiscoveryTopic(deviceId: String) = "homeassistant/button/${deviceId}_show_desktop/config"
    fun desktopBackDiscoveryTopic(deviceId: String) = "homeassistant/button/${deviceId}_back_to_dashboard/config"
    fun desktopSensorDiscoveryTopic(deviceId: String) = "homeassistant/binary_sensor/${deviceId}_desktop_mode/config"
    fun desktopMinutesDiscoveryTopic(deviceId: String) = "homeassistant/number/${deviceId}_desktop_minutes/config"

    private fun defaultId(domain: String, deviceName: String, objectSuffix: String): String {
        val slug = deviceName.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return if (slug.isEmpty()) "" else ",\"default_entity_id\":\"$domain.${slug}_$objectSuffix\""
    }

    fun desktopShowConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Show Desktop","unique_id":"${deviceId}_show_desktop","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${desktopCommandTopic(deviceId)}","payload_press":"ON","icon":"mdi:tablet"${defaultId("button", deviceName, "show_desktop")}}"""
    }

    fun desktopBackConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Back to Dashboard","unique_id":"${deviceId}_back_to_dashboard","device":${device(deviceId, name)},${availability(deviceId)},"command_topic":"${desktopCommandTopic(deviceId)}","payload_press":"OFF","icon":"mdi:view-dashboard"${defaultId("button", deviceName, "back_to_dashboard")}}"""
    }

    fun desktopSensorConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Desktop Mode","unique_id":"${deviceId}_desktop_mode","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${desktopStateTopic(deviceId)}","json_attributes_topic":"${desktopAttributesTopic(deviceId)}","payload_on":"ON","payload_off":"OFF","icon":"mdi:tablet-dashboard"${defaultId("binary_sensor", deviceName, "desktop_mode")}}"""
    }

    fun desktopMinutesConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        return """{"name":"Desktop Minutes","unique_id":"${deviceId}_desktop_minutes","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${desktopMinutesStateTopic(deviceId)}","command_topic":"${desktopMinutesCommandTopic(deviceId)}","min":5,"max":240,"step":5,"mode":"box","unit_of_measurement":"min","icon":"mdi:timer-sand","entity_category":"config"${defaultId("number", deviceName, "desktop_minutes")}}"""
    }

    // ── Bridge memory sensor (diagnostic, fleet 2026-10-22, BridgeMemory) ────────
    // State = the Bridge process PSS in MB; attributes = heap split, system free RAM, uptimes. Published hourly,
    // on a >= 10 % PSS move and with every state burst. default_entity_id keeps the id <slug>_bridge_memory (HA
    // would otherwise prefix the area, like the Wi-Fi Signal sensor got).

    fun bridgeMemoryDiscoveryTopic(deviceId: String) = "homeassistant/sensor/${deviceId}_bridge_memory/config"

    fun bridgeMemoryStateTopic(deviceId: String) = "portal/$deviceId/sensor/bridge_memory"

    fun bridgeMemoryAttributesTopic(deviceId: String) = "portal/$deviceId/sensor/bridge_memory/attributes"

    fun bridgeMemoryConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        val slug = deviceName.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')
        val defId = if (slug.isNotEmpty()) ",\"default_entity_id\":\"sensor.${slug}_bridge_memory\"" else ""
        return """{"name":"Bridge Memory","unique_id":"${deviceId}_bridge_memory","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${bridgeMemoryStateTopic(deviceId)}","json_attributes_topic":"${bridgeMemoryAttributesTopic(deviceId)}","device_class":"data_size","unit_of_measurement":"MB","state_class":"measurement","suggested_display_precision":0,"icon":"mdi:memory","entity_category":"diagnostic"$defId}"""
    }

    // ── Music link sensor (diagnostic, fleet 2026-11-22, review b6-06) ────────────
    // State = off / idle / connecting / streaming / down (the Sendspin link to Music Assistant); attributes = drops, sync
    // error, underruns, trims, pads, buffer, rtt / clock offset, codec, mute, focus. Published on a change + every 10 min.

    fun musicLinkDiscoveryTopic(deviceId: String) = "homeassistant/sensor/${deviceId}_music_link/config"

    fun musicLinkStateTopic(deviceId: String) = "portal/$deviceId/sensor/music_link"

    fun musicLinkAttributesTopic(deviceId: String) = "portal/$deviceId/sensor/music_link/attributes"

    fun musicLinkConfigPayload(deviceId: String, deviceName: String): String {
        val name = deviceName.escape()
        val slug = deviceName.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')
        val defId = if (slug.isNotEmpty()) ",\"default_entity_id\":\"sensor.${slug}_music_link\"" else ""
        return """{"name":"Music Link","unique_id":"${deviceId}_music_link","device":${device(deviceId, name)},${availability(deviceId)},"state_topic":"${musicLinkStateTopic(deviceId)}","json_attributes_topic":"${musicLinkAttributesTopic(deviceId)}","icon":"mdi:music-note-eighth","entity_category":"diagnostic"$defId}"""
    }

    // ── Stale entity cleanup ──────────────────────────────────────────────────

    fun staleTopics(deviceId: String) = listOf(
        "homeassistant/select/${deviceId}_rotation/config",
        "homeassistant/sensor/${deviceId}_tilt/config"
    )

    // All command topics. Old builds set "retain":true on the HA configs, so the
    // broker still holds the last command (e.g. screen OFF) and replays it at every
    // connect — locking the screen and killing the camera on every app start.
    // Cleared (empty retained publish) before subscribing.
    fun commandTopics(deviceId: String) = listOf(
        commandTopic(deviceId),
        sensitivityCommandTopic(deviceId),
        micMuteCommandTopic(deviceId),
        volumeCommandTopic(deviceId),
        volumeMuteCommandTopic(deviceId),
        brightnessCommandTopic(deviceId),
        cameraCommandTopic(deviceId),
        motionSensitivityCommandTopic(deviceId),
        motionEnableCommandTopic(deviceId),
        streamEnableCommandTopic(deviceId),
        soundCommandTopic(deviceId),
        showDashboardCommandTopic(deviceId),
        screensaverCommandTopic(deviceId),
        screensaverDismissCommandTopic(deviceId),
        avaOverlaysCloseCommandTopic(deviceId),
        screensaverHoldCommandTopic(deviceId),
        presenceEnableCommandTopic(deviceId),
        screenTimeoutCommandTopic(deviceId),
        screenTimeoutMinsCommandTopic(deviceId),
        tempOffsetCommandTopic(deviceId),
        dashboardPathCommandTopic(deviceId),
        navigateCommandTopic(deviceId),
        dlnaCommandTopic(deviceId),
        sendspinCommandTopic(deviceId),
        npOverlayCommandTopic(deviceId),
        avaKeepAliveCommandTopic(deviceId),
        selfHealCommandTopic(deviceId),
        youtubeCommandTopic(deviceId)
    )

    // ── Shared helpers ────────────────────────────────────────────────────────

    private fun device(deviceId: String, escapedName: String): String {
        val mac = wifiMac()
        val connections = if (mac != null) ""","connections":[["mac","$mac"]]""" else ""
        val sw = BuildConfig.VERSION_NAME + if (BuildConfig.FLEET_SHA.isEmpty()) "" else "-fleet+${BuildConfig.FLEET_SHA}"
        return """{"identifiers":["$deviceId"],"name":"$escapedName","model":"Meta Portal","manufacturer":"Meta","sw_version":"$sw"$connections}"""
    }

    // ── Wi-Fi MAC (fleet 2026-10-21) ──────────────────────────────────────────
    // The device's "connections" carry the Wi-Fi MAC so HA can join this device to the Deco's
    // client tracker by MAC (Spatial Context draws the Portal -> Deco link + signal). Read from the
    // wlan0 interface (Android 9/10 still allow it; WifiInfo gives 02:00:00:00:00:00 without a
    // privileged permission). Cached once found; null = no "connections" (as before). HA only adds
    // connections, so a later build without it leaves the MAC on the device (harmless).

    @Volatile private var cachedWifiMac: String? = null

    fun wifiMac(): String? {
        cachedWifiMac?.let { return it }
        val mac = try {
            java.net.NetworkInterface.getByName("wlan0")?.hardwareAddress
                ?.takeIf { it.size == 6 }
                ?.joinToString(":") { "%02x".format(it) }
        } catch (e: Exception) { null }
        if (mac == null || mac == "00:00:00:00:00:00" || mac == "02:00:00:00:00:00") return null
        cachedWifiMac = mac
        return mac
    }

    // ── Availability (fleet 2026-10-08) ───────────────────────────────────────
    // Every per-Portal entity follows portal/<id>/availability: the broker publishes the retained
    // last will 'offline' when the Bridge's session dies (keepalive x 1.5 without a packet), the
    // Bridge publishes 'online' (retained) right after every connect and 'offline' on a clean stop.
    // The two "Portal Fleet" entities (identical config from every Portal) deliberately carry none:
    // one Portal going away must not grey out the fleet-wide button / text.

    const val AVAILABILITY_ONLINE = "online"
    const val AVAILABILITY_OFFLINE = "offline"

    fun availabilityTopic(deviceId: String) = "portal/$deviceId/availability"

    /** JSON members (no braces) added after "device" in every per-Portal discovery config. */
    private fun availability(deviceId: String) =
        "\"availability_topic\":\"${availabilityTopic(deviceId)}\",\"payload_available\":\"$AVAILABILITY_ONLINE\",\"payload_not_available\":\"$AVAILABILITY_OFFLINE\""

    private fun String.escape() = replace("\"", "\\\"")
}
