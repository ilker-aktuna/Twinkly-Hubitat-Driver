/**
 *  Twinkly Local Driver for Hubitat
 *  API: https://xled-docs.readthedocs.io/en/latest/rest_api.html (unofficial, community docs)
 * Written by ilker Aktuna
 */
import groovy.json.JsonOutput
import groovy.transform.Field

// Twinkly scale: [hue 0-359, saturation 0-255]
@Field static final Map FLASH_COLORS = [
    "red": [0, 255], "orange": [30, 255], "yellow": [55, 255], "green": [120, 255],
    "cyan": [180, 255], "blue": [240, 255], "purple": [280, 255], "pink": [330, 255], "white": [0, 0]]

metadata {
    definition(name: "Twinkly Local", namespace: "ice", author: "Ice", singleThreaded: true) {
        capability "Actuator"
        capability "Initialize"
        capability "Refresh"
        capability "Switch"
        capability "SwitchLevel"
        capability "ColorControl"
        capability "ColorMode"
        capability "LightEffects"

        command "setTwinklyMode", [[name: "Mode*", type: "ENUM",
                constraints: ["off", "color", "effect", "movie", "demo", "playlist"]]]

        command "flashColor", [
                [name: "Color*", type: "ENUM", constraints: ["red", "orange", "yellow", "green",
                        "cyan", "blue", "purple", "pink", "white"]],
                [name: "Seconds", type: "NUMBER", description: "Default 10"],
                [name: "Level", type: "NUMBER", description: "Brightness 1-100, default 100"]]
        command "setEffectByName", [[name: "Name*", type: "STRING"]]

        attribute "twinklyMode", "string"
        attribute "connection", "string"
    }

    preferences {
        input name: "deviceIp", type: "text", title: "Twinkly IP address", required: true
        input name: "onMode", type: "enum", title: "Mode used by 'On'",
                options: ["last", "movie", "effect", "color", "demo", "playlist"], defaultValue: "last"
        input name: "pollMinutes", type: "enum", title: "Polling interval (minutes)",
                options: ["0", "1", "5", "10", "30"], defaultValue: "5"
        input name: "logEnable", type: "bool", title: "Debug logging", defaultValue: true
    }
}

// ---------- Lifecycle ----------

def installed() {
    initialize()
}

def updated() {
    state.remove("token")
    state.remove("tokenExpires")
    initialize()
    if (logEnable) runIn(1800, "logsOff")
}

def initialize() {
    unschedule()
    switch (pollMinutes ?: "5") {
        case "1":  runEvery1Minute("refresh"); break
        case "5":  runEvery5Minutes("refresh"); break
        case "10": runEvery10Minutes("refresh"); break
        case "30": runEvery30Minutes("refresh"); break
    }
    if (deviceIp) {
        // unschedule() above also cancels a pending flash restore, so run it now
        if (state.flashSnapshot) runIn(1, "restoreAfterFlash")
        runIn(3, "refresh")
        runIn(5, "loadDeviceInfo")
    }
}

def logsOff() {
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}

// ---------- Switch / Level ----------

def on() {
    cancelFlash()
    String target = onMode ?: "last"
    if (target == "last") target = state.lastMode ?: "movie"
    // "movie" fails if nothing is uploaded, so fall back to a built-in effect
    if (!setMode(target) && target != "effect") setMode("effect")
}

def off() {
    cancelFlash()
    def current = apiGet("led/mode")?.mode
    if (current) rememberMode(current)
    setMode("off")
}

def setLevel(level, duration = null) {
    cancelFlash()
    int value = clamp(level, 0, 100)
    if (value == 0) {
        off()
        return
    }
    if (postBrightness(value) && device.currentValue("switch", true) != "on") on()
}

private boolean postBrightness(int value) {
    if (!apiPost("led/out/brightness", [mode: "enabled", type: "A", value: value])) return false
    sendEvent(name: "level", value: value, unit: "%")
    return true
}

// ---------- Color (firmware 2.7.1+) ----------

def setColor(Map color) {
    cancelFlash()
    int hue = clamp(color.hue != null ? color.hue : (device.currentValue("hue") ?: 0), 0, 100)
    int sat = clamp(color.saturation != null ? color.saturation : (device.currentValue("saturation") ?: 100), 0, 100)

    // Hubitat: hue/sat 0-100. Twinkly: hue 0-359, sat/value 0-255. Brightness is handled by setLevel.
    Map body = [hue: Math.round(hue * 359 / 100) as int,
                saturation: Math.round(sat * 255 / 100) as int,
                value: 255]

    if (!apiPost("led/color", body)) {
        log.warn "Color could not be set. It requires Twinkly firmware 2.7.1 or newer."
        return
    }
    setMode("color")
    publishColor(hue, sat)

    // Not setLevel(): it may call on(), which would leave color mode
    if (color.level != null) {
        if ((color.level as int) == 0) off()
        else postBrightness(clamp(color.level, 1, 100))
    }
}

def setHue(hue) {
    setColor([hue: hue])
}

def setSaturation(saturation) {
    setColor([saturation: saturation])
}

// ---------- Effects ----------

def setEffect(number) {
    cancelFlash()
    List effects = state.effects ?: loadEffects()
    int index = number as int
    if (index < 0 || index >= effects.size()) {
        log.warn "Effect ${index} does not exist (0..${effects.size() - 1})"
        return
    }
    Map effect = effects[index]
    boolean ok
    if (effect.type == "movie") {
        ok = apiPost("movies/current", [id: effect.id]) && setMode("movie")
    } else {
        ok = apiPost("led/effects/current", [effect_id: effect.id]) &&
                setMode("effect", [effect_id: effect.id])
    }
    if (ok) {
        state.effectIndex = index
        sendEvent(name: "effectName", value: effect.name)
    }
}

// Uploaded movies keep their own names, built-in effects are "Effect 1", "Effect 2", ...
def setEffectByName(String name) {
    String wanted = name?.trim()
    if (!wanted) return

    List effects = state.effects ?: loadEffects()
    int index = findEffect(effects, wanted)
    if (index < 0) {
        // It may have been uploaded after the last refresh
        effects = loadEffects()
        index = findEffect(effects, wanted)
    }
    if (index < 0) {
        log.warn "No effect named '${wanted}'. Available: ${effects*.name.join(', ')}"
        return
    }
    setEffect(index)
}

// The device cuts movie names to 15 characters, so a longer full name must match too
private int findEffect(List effects, String wanted) {
    int index = effects.findIndexOf { it.name.equalsIgnoreCase(wanted) }
    if (index >= 0) return index
    return effects.findIndexOf {
        it.type == "movie" && it.name.length() >= 15 && wanted.toLowerCase().startsWith(it.name.toLowerCase())
    }
}

// Picks up effect changes made outside Hubitat (e.g. in the Twinkly app)
private void syncCurrentEffect(String mode) {
    if (!(mode in ["effect", "movie"])) return

    def current = apiGet(mode == "effect" ? "led/effects/current" : "movies/current", true)
    def id = mode == "effect" ? current?.effect_id : current?.id
    if (id == null) return

    List effects = state.effects ?: []
    int index = effects.findIndexOf { it.type == mode && (it.id as int) == (id as int) }
    if (index < 0) return

    state.effectIndex = index
    sendEvent(name: "effectName", value: effects[index].name)
}

def setNextEffect() {
    stepEffect(1)
}

def setPreviousEffect() {
    stepEffect(-1)
}

private void stepEffect(int step) {
    List effects = state.effects ?: loadEffects()
    if (!effects) return
    int current = state.effectIndex == null ? (step > 0 ? -1 : 0) : state.effectIndex as int
    setEffect((current + step + effects.size()) % effects.size())
}

// Built-in effects first, then uploaded movies (firmware 2.5.6+)
private List loadEffects() {
    List effects = []

    int count = (apiGet("led/effects")?.effects_number ?: 0) as int
    for (int i = 0; i < count; i++) {
        effects << [type: "effect", id: i, name: "Effect ${i + 1}".toString()]
    }

    apiGet("movies", true)?.movies?.each { movie ->
        effects << [type: "movie", id: movie.id, name: (movie.name ?: "Movie ${movie.id}").toString()]
    }

    if (effects) {
        state.effects = effects
        Map names = [:]
        effects.eachWithIndex { effect, i -> names[i.toString()] = effect.name }
        sendEvent(name: "lightEffects", value: JsonOutput.toJson(names))
    }
    return effects
}

// ---------- Flash (temporary color, then restore) ----------

// No events are sent during a flash, so Hubitat rules do not see it as a state change
def flashColor(String colorName, seconds = null, level = null) {
    List hs = FLASH_COLORS[colorName?.trim()?.toLowerCase()]
    if (!hs) {
        log.warn "Unknown color '${colorName}'. Use one of: ${FLASH_COLORS.keySet().join(', ')}"
        return
    }
    int duration = clamp(seconds ?: 10, 1, 3600)
    int brightness = clamp(level ?: 100, 1, 100)

    // A flash during a flash keeps the original snapshot
    if (!state.flashSnapshot) {
        def mode = apiGet("led/mode")?.mode
        def color = apiGet("led/color", true)
        if (!mode || color?.hue == null) {
            log.warn "Flash skipped: device state could not be read (color needs firmware 2.7.1+)"
            return
        }
        def current = apiGet("led/out/brightness", true)
        state.flashSnapshot = [
                mode: mode == "rt" ? (state.lastMode ?: "off") : mode,
                effectId: mode == "effect" ? apiGet("led/effects/current", true)?.effect_id : null,
                color: [hue: color.hue, saturation: color.saturation, value: color.value],
                brightness: current?.value != null ? [mode: current.mode, value: current.value] : null]
    }

    state.flashUntil = now() + duration * 1000L
    state.flashRetries = 0
    runIn(duration, "restoreAfterFlash")

    boolean ok = apiPost("led/color", [hue: hs[0], saturation: hs[1], value: 255]) &&
            apiPost("led/out/brightness", [mode: "enabled", type: "A", value: brightness]) &&
            apiPost("led/mode", [mode: "color"])
    if (!ok) {
        log.warn "Flash failed, restoring previous state"
        restoreAfterFlash()
    }
}

def restoreAfterFlash() {
    Map snapshot = state.flashSnapshot
    if (!snapshot) return

    boolean settingsOk = restoreFlashSettings(snapshot)
    Map body = [mode: snapshot.mode]
    if (snapshot.effectId != null) body.effect_id = snapshot.effectId

    if (apiPost("led/mode", body) && settingsOk) {
        clearFlash()
        return
    }

    int retries = (state.flashRetries ?: 0) as int
    if (retries < 3) {
        state.flashRetries = retries + 1
        runIn(10, "restoreAfterFlash")
    } else {
        log.warn "Could not restore the state after flash"
        clearFlash()
    }
}

// A new command during a flash wins: restore color and brightness, then let the command set the mode
private void cancelFlash() {
    Map snapshot = state.flashSnapshot
    if (!snapshot) return

    unschedule("restoreAfterFlash")
    restoreFlashSettings(snapshot)
    clearFlash()
}

private boolean restoreFlashSettings(Map snapshot) {
    boolean ok = apiPost("led/color", snapshot.color)
    if (snapshot.brightness) {
        ok = apiPost("led/out/brightness", snapshot.brightness + [type: "A"]) && ok
    }
    return ok
}

private void clearFlash() {
    state.remove("flashSnapshot")
    state.remove("flashUntil")
    state.remove("flashRetries")
}

// ---------- Device info ----------

// Shown in the "Data" section of the Hubitat device page
def loadDeviceInfo() {
    def info = apiGet("gestalt", true)
    if (info) {
        [deviceName: info.device_name, model: info.product_code,
         ledCount: info.number_of_led, ledProfile: info.led_profile].each { key, value ->
            if (value != null) updateDataValue(key, value.toString())
        }
    }
    def version = apiGet("fw/version", true)?.version
    if (version) updateDataValue("firmware", version.toString())
}

// ---------- Mode / State ----------

def setTwinklyMode(String mode) {
    cancelFlash()
    setMode(mode)
}

private boolean setMode(String mode, Map extra = [:]) {
    if (!apiPost("led/mode", [mode: mode] + extra)) return false
    rememberMode(mode)
    publishMode(mode)
    return true
}

private void rememberMode(String mode) {
    if (!(mode in ["off", "rt"])) state.lastMode = mode
}

private void publishMode(String mode) {
    sendEvent(name: "switch", value: mode == "off" ? "off" : "on")
    sendEvent(name: "twinklyMode", value: mode)
    if (mode != "off") sendEvent(name: "colorMode", value: mode == "color" ? "RGB" : "EFFECTS")
}

private void publishColor(int hue, int sat) {
    sendEvent(name: "hue", value: hue)
    sendEvent(name: "saturation", value: sat)
    sendEvent(name: "color", value: JsonOutput.toJson([hue: hue, saturation: sat]))
    sendEvent(name: "colorName", value: colorName(hue, sat))
}

private String colorName(int hue, int sat) {
    if (sat < 10) return "White"
    List names = [[4, "Red"], [12, "Orange"], [19, "Yellow"], [42, "Green"],
                  [54, "Cyan"], [70, "Blue"], [82, "Purple"], [94, "Pink"]]
    return names.find { hue <= it[0] }?.getAt(1) ?: "Red"
}

def refresh() {
    // Do not record the temporary flash state as the real one
    if (state.flashSnapshot && now() < (state.flashUntil ?: 0)) return

    def mode = apiGet("led/mode")?.mode
    if (!mode) return
    rememberMode(mode)
    publishMode(mode)

    def brightness = apiGet("led/out/brightness", true)
    if (brightness?.value != null) {
        int level = brightness.mode == "disabled" ? 100 : clamp(brightness.value, 0, 100)
        sendEvent(name: "level", value: level, unit: "%")
    }

    def color = apiGet("led/color", true)
    if (color?.hue != null) {
        publishColor(Math.round(color.hue * 100 / 359) as int,
                Math.round(color.saturation * 100 / 255) as int)
    }

    loadEffects()
    syncCurrentEffect(mode)
}

// ---------- HTTP / Authentication ----------

private String baseUri() {
    return "http://${deviceIp?.trim()}/xled/v1/"
}

// The API has no user/password: login sends a random challenge, verify echoes the response
private boolean login() {
    byte[] challenge = new byte[32]
    new Random().nextBytes(challenge)

    try {
        Map auth = httpJson("post", "login", [challenge: challenge.encodeBase64().toString()], null)
        if (!auth?.authentication_token) {
            log.warn "Login failed: ${auth}"
            return false
        }
        Map verify = httpJson("post", "verify",
                ["challenge-response": auth["challenge-response"]], auth.authentication_token)
        if (verify?.code != 1000) {
            log.warn "Verify failed: ${verify}"
            return false
        }
        state.token = auth.authentication_token
        long lifetime = (auth.authentication_token_expires_in ?: 14400) as long
        state.tokenExpires = now() + (lifetime - 60) * 1000
        return true
    } catch (Exception e) {
        log.warn "Cannot log in to Twinkly at ${deviceIp}: ${e.message}"
        sendEvent(name: "connection", value: "offline")
        return false
    }
}

private Map httpJson(String method, String path, Map body, String token) {
    Map params = [uri: baseUri() + path, contentType: "application/json", timeout: 5]
    if (token) params.headers = ["X-Auth-Token": token]
    if (body != null) {
        params.requestContentType = "application/json"
        params.body = JsonOutput.toJson(body)
    }

    Map result = null
    def handler = { resp -> result = resp.data as Map }
    if (method == "post") httpPost(params, handler)
    else httpGet(params, handler)

    if (logEnable) log.debug "${method.toUpperCase()} ${path} ${body ?: ''} -> ${result}"
    return result
}

// Returns the response map on success, otherwise null
private Map apiCall(String method, String path, Map body, boolean optional, boolean retry = true) {
    if (!deviceIp) {
        log.warn "Twinkly IP address is not set"
        return null
    }
    if (!state.token || now() > (state.tokenExpires ?: 0)) {
        if (!login()) return null
    }

    try {
        Map result = httpJson(method, path, body, state.token)
        sendEvent(name: "connection", value: "online")
        if (result?.code != null && result.code != 1000) {
            if (!optional) log.warn "${path} returned application code ${result.code}"
            return null
        }
        return result
    } catch (groovyx.net.http.HttpResponseException e) {
        // 401: token expired, or another client (e.g. the Twinkly app) logged in
        if (e.response?.status == 401 && retry) {
            state.remove("token")
            return apiCall(method, path, body, optional, false)
        }
        if (!optional) log.warn "${path} failed: HTTP ${e.response?.status}"
        return null
    } catch (Exception e) {
        log.warn "${path} failed: ${e.message}"
        sendEvent(name: "connection", value: "offline")
        return null
    }
}

private Map apiGet(String path, boolean optional = false) {
    return apiCall("get", path, null, optional)
}

private boolean apiPost(String path, Map body) {
    return apiCall("post", path, body, false) != null
}

private int clamp(value, int min, int max) {
    return Math.max(min, Math.min(max, value as int))
}

