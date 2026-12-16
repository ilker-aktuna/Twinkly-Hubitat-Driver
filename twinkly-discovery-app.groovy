/**
 *  Twinkly Discovery for Hubitat
 *  Finds Twinkly devices on the local network and creates "Twinkly Local" devices for them.
 *  Needs the "Twinkly Local" driver (twinkly-hubitat-driver.groovy).
 *
 *  Discovery: UDP broadcast to port 5555 with the message 0x01 + "discover", every reply is
 *  confirmed with GET /xled/v1/gestalt. Optional fallback: scan the hub's /24 subnet.
 *  written by ilker Aktuna
 */
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

definition(
    name: "Twinkly Discovery",
    namespace: "ice",
    author: "Ice",
    description: "Finds Twinkly lights on your network and adds them as devices",
    category: "Convenience",
    singleInstance: true,
    singleThreaded: true,
    iconUrl: "",
    iconX2Url: "",
    iconX3Url: ""
)

preferences {
    page(name: "mainPage")
}

// ---------- Page ----------

def mainPage() {
    boolean busy = state.discovering ? true : false

    // While searching the page only shows the progress and refreshes itself.
    // The device list and the other inputs appear when the search is over, so nothing changes under the user's hands.
    dynamicPage(name: "mainPage", title: "Twinkly Discovery", install: true, uninstall: true,
            refreshInterval: busy ? 3 : 0) {

        if (busy) {
            section("Searching") {
                paragraph "Searching... ${state.found?.size() ?: 0} device(s) found so far. " +
                        "The list appears when the search is over."
                input name: "btnStop", type: "button", title: "Stop search"
            }
        } else {
            section("Search") {
                input name: "btnSearch", type: "button", title: "Search for Twinkly devices"
                input name: "useScan", type: "bool", defaultValue: false, submitOnChange: true,
                        title: "Also scan the hub's subnet (slower, use it if the broadcast finds nothing)"
            }

            section("Devices") {
                Map options = deviceOptions()
                if (options) {
                    input name: "selectedDevices", type: "enum", multiple: true, options: options, submitOnChange: true,
                            title: "Devices to add (tap Done to create them)"
                } else {
                    paragraph "Nothing found yet. Press the search button."
                }
                String members = memberSummary()
                if (members) paragraph members
            }

            section("Add by IP address") {
                input name: "manualIp", type: "text", title: "Twinkly IP address", submitOnChange: true
                input name: "btnTestIp", type: "button", title: "Check this IP"
                if (state.testResult) paragraph state.testResult
            }

            section("Groups") {
                input name: "groupMode", type: "enum", defaultValue: "master", required: true,
                        title: "Twinkly groups",
                        options: ["master": "Add only the group master", "all": "Add every device"]
                input name: "fanOut", type: "bool", defaultValue: false,
                        title: "Also send color, brightness and mode commands to the group slaves"
            }

            section("Options") {
                input name: "autoUpdateIp", type: "bool", defaultValue: true,
                        title: "Keep IP addresses up to date (checks once a day)"
                input name: "logEnable", type: "bool", defaultValue: true, submitOnChange: true,
                        title: "Debug logging"
            }
        }

        section("Diagnostics (last search)") {
            paragraph diagnostics()
        }
    }
}

def appButtonHandler(String button) {
    if (button == "btnSearch") startDiscovery()
    if (button == "btnStop") stopDiscovery()
    if (button == "btnTestIp") testIp(manualIp)
}

// Debug logging is on unless it was switched off explicitly
private boolean debugOn() {
    return logEnable != false
}

private void bump(String key) {
    Map stats = state.stats ?: [:]
    stats[key] = (stats[key] ?: 0) + 1
    state.stats = stats
}

private String diagnostics() {
    Map stats = state.stats ?: [:]
    if (!stats && !state.hubIpUsed) return "No search has been run yet."
    List lines = [
        "Hub IP: ${location.hub?.localIP ?: 'unknown'}",
        "Subnet scan: ${state.scanUsed ? 'on' : 'off'}${state.scanNext ? ', last batch started at .' + state.scanNext : ''}",
        "UDP replies: ${stats.udp ?: 0}${state.lastUdp ? ' (first: ' + state.lastUdp + ')' : ''}",
        "HTTP probes sent: ${stats.sent ?: 0}, answered with HTTP 200: ${stats.ok ?: 0}, not recognised as Twinkly: ${stats.notTwinkly ?: 0}",
        "Twinkly devices found: ${state.found?.size() ?: 0}"]
    if (state.lastUdp == "unreadable" && state.lastUdpRaw) lines << "Raw UDP reply: ${state.lastUdpRaw}"
    if (state.sampleBody) lines << "Reply that was not recognised: ${state.sampleBody}"
    if (state.firstError) lines << "First probe error: ${state.firstError} (errors are normal for addresses without a device)"
    return lines.join("<br>")
}

// ---------- Lifecycle ----------

def installed() {
    initialize()
}

def updated() {
    initialize()
}

def initialize() {
    unschedule("scheduledRediscovery")
    if (autoUpdateIp) schedule("0 15 4 * * ?", "scheduledRediscovery")
    createDevices()
    refreshGroupMembers()
}

// ---------- Discovery ----------

def stopDiscovery() {
    unschedule("sendUdpDiscovery")
    unschedule("scanBatch")
    unschedule("finishDiscovery")
    finishDiscovery()
}

def startDiscovery() {
    unschedule("sendUdpDiscovery")
    unschedule("scanBatch")
    unschedule("finishDiscovery")
    state.scanUsed = useScan ? true : false
    state.scanNext = null
    state.lastUdpRaw = null
    state.found = [:]
    state.probed = []
    state.stats = [:]
    state.lastUdp = null
    state.sampleBody = null
    state.firstError = null
    state.hubIpUsed = location.hub?.localIP
    state.discovering = true
    log.info "Twinkly search started (subnet scan: ${useScan ? 'on' : 'off'}, hub IP: ${location.hub?.localIP})"

    sendUdpDiscovery()
    runIn(2, "sendUdpDiscovery")

    if (useScan) {
        runIn(1, "scanBatch", [data: [next: 1]])
        runIn(40, "finishDiscovery")
    } else {
        runIn(6, "finishDiscovery")
    }
}

def scheduledRediscovery() {
    startDiscovery()
}

def sendUdpDiscovery() {
    // 0x01 followed by the text "discover"
    def action = new hubitat.device.HubAction(
            "01646973636f766572",
            hubitat.device.Protocol.LAN,
            [type: hubitat.device.HubAction.Type.LAN_TYPE_UDPCLIENT,
             destinationAddress: "255.255.255.255:5555",
             encoding: hubitat.device.HubAction.Encoding.HEX_STRING,
             callback: "udpResponse",
             parseWarning: true])
    sendHubCommand(action)
}

def udpResponse(response) {
    String ip = ipFromReply(response)
    bump("udp")
    if (!state.lastUdp) {
        state.lastUdp = "${ip ?: 'unreadable'}"
        state.lastUdpRaw = "${response instanceof CharSequence ? 'text' : 'object'}: ${response}".take(300)
    }
    if (debugOn()) log.debug "UDP reply: ${response} -> ${ip}"
    if (ip) probe(ip)
}

// Reply: 4 bytes of the IP address in reverse order, "OK", then the device name.
// Depending on the platform the callback gets a text description or a response object,
// so several ways of reading it are tried. The sender address is the fallback.
private String ipFromReply(response) {
    Map msg = null
    try {
        String raw = response instanceof CharSequence ? response.toString() : response.description?.toString()
        if (raw) msg = parseLanMessage(raw)
    } catch (Exception e) {
        // not a LAN description
    }

    List candidates = []
    if (msg?.payload) candidates << msg.payload.toString().toUpperCase()
    if (msg?.body) candidates << msg.body.toString().toUpperCase()
    try {
        if (response.body) candidates << response.body.toString().toUpperCase()
    } catch (Exception e) {
        // property not available
    }
    try {
        if (response.payload) candidates << response.payload.toString().toUpperCase()
    } catch (Exception e) {
        // property not available
    }

    for (String payload : candidates) {
        if (payload.length() >= 12 && payload ==~ /[0-9A-F]+/ && payload.substring(8, 12) == "4F4B") {
            return (3..0).collect { Integer.parseInt(payload.substring(it * 2, it * 2 + 2), 16) }.join(".")
        }
    }

    String senderHex = msg?.ip?.toString()
    if (!senderHex) {
        try {
            senderHex = response.ip?.toString()
        } catch (Exception e) {
            // property not available
        }
    }
    if (senderHex ==~ /(?i)[0-9a-f]{8}/) {
        return (0..3).collect { Integer.parseInt(senderHex.substring(it * 2, it * 2 + 2), 16) }.join(".")
    }
    return null
}

def scanBatch(Map data) {
    String base = hubSubnet()
    if (!base) {
        log.warn "Cannot scan: the hub's IP address is unknown"
        return
    }
    int first = data.next as int
    int last = Math.min(first + 24, 254)
    state.scanNext = first
    (first..last).each { probe("${base}.${it}") }
    if (last < 254) runIn(3, "scanBatch", [data: [next: last + 1]])
}

private String hubSubnet() {
    String ip = location.hub?.localIP
    return ip ? ip.substring(0, ip.lastIndexOf(".")) : null
}

private void probe(String ip) {
    List probed = state.probed ?: []
    if (ip in probed) return
    state.probed = probed + ip
    bump("sent")
    asynchttpGet("probeResponse", [uri: "http://${ip}/xled/v1/gestalt", timeout: 3], [ip: ip])
}

def probeResponse(response, Map data) {
    if (response.hasError()) {
        if (!state.firstError) {
            try {
                state.firstError = "${data.ip}: ${response.getErrorMessage()}".take(150)
            } catch (Exception e) {
                state.firstError = "${data.ip}: error"
            }
        }
        return
    }
    if (response.status != 200) return
    bump("ok")

    // The body may arrive as text or already parsed, depending on the content type
    def body = null
    try {
        body = response.json
    } catch (Exception e) {
        // not parsed, try the raw text
    }
    if (!(body instanceof Map)) {
        try {
            body = new JsonSlurper().parseText(response.data?.toString())
        } catch (Exception e) {
            body = null
        }
    }

    if (!registerDevice(data.ip, body instanceof Map ? (Map) body : null)) {
        bump("notTwinkly")
        if (!state.sampleBody) state.sampleBody = "${data.ip}: ${response.data}".take(150)
    }
}

// Adds a device to the found list when the gestalt reply looks like a Twinkly
private boolean registerDevice(String ip, Map info) {
    boolean twinkly = info != null && info.code == 1000 &&
            (info.product_name?.toString()?.equalsIgnoreCase("Twinkly") ||
             info.device_name?.toString()?.startsWith("Twinkly"))
    if (!twinkly) return false

    String id = (info.mac ?: info.hw_id ?: ip).toString().replace(":", "").toUpperCase()
    String dni = "TWINKLY-${id}"
    Map found = state.found ?: [:]
    found[dni] = [ip: ip, name: info.device_name ?: "Twinkly ${id}", model: info.product_code,
                  leds: info.number_of_led, role: "unknown", masterId: ""]
    state.found = found
    if (debugOn()) log.debug "Found ${dni} at ${ip}: ${info.device_name} ${info.product_code}"
    return true
}

// Manual check of one address. It shows the exact error on the page if the device cannot be reached.
private void testIp(String ip) {
    ip = ip?.trim()
    if (!ip) {
        state.testResult = "Enter an IP address first."
        return
    }
    try {
        Map info = twinklyRequest(ip, "get", "gestalt", null, null)
        if (registerDevice(ip, info)) {
            Map found = state.found
            enrichDevice(found.values().find { it.ip == ip })
            state.found = found
            state.testResult = "Found a Twinkly at ${ip}. Select it in the Devices list below and press Done."
        } else {
            state.testResult = "${ip} answered, but it does not look like a Twinkly: ${info}".take(250)
        }
    } catch (Exception e) {
        state.testResult = "${ip} could not be reached: ${e.message}".take(250)
    }
    log.info "Check ${ip}: ${state.testResult}"
}

def finishDiscovery() {
    state.discovering = false
    Map found = state.found ?: [:]

    // Firmware and group role need a login, which is done one device at a time
    found.each { String dni, Map device -> enrichDevice(device) }
    state.found = found

    Map stats = state.stats ?: [:]
    log.info "Twinkly search finished: ${found.size()} device(s) found " +
            "(UDP replies: ${stats.udp ?: 0}, HTTP probes: ${stats.sent ?: 0}, answered: ${stats.ok ?: 0})"
    if (autoUpdateIp) updateChildIps()
    refreshGroupMembers()
}

private void enrichDevice(Map device) {
    if (!device) return
    try {
        device.firmware = twinklyRequest(device.ip, "get", "fw/version", null, null)?.version
        String token = twinklyLogin(device.ip)
        if (token) {
            def sync = twinklyRequest(device.ip, "get", "led/movie/config", null, token)?.sync
            device.role = sync?.mode ?: "none"
            device.masterId = sync?.master_id?.toString() ?: ""
        }
    } catch (Exception e) {
        log.warn "Could not read details of ${device.ip}: ${e.message}"
    }
}

// ---------- Twinkly requests (used for details and group role only) ----------

private String twinklyLogin(String ip) {
    byte[] challenge = new byte[32]
    new Random().nextBytes(challenge)

    Map auth = twinklyRequest(ip, "post", "login", [challenge: challenge.encodeBase64().toString()], null)
    if (!auth?.authentication_token) return null
    Map verify = twinklyRequest(ip, "post", "verify",
            ["challenge-response": auth["challenge-response"]], auth.authentication_token)
    return verify?.code == 1000 ? auth.authentication_token : null
}

private Map twinklyRequest(String ip, String method, String path, Map body, String token) {
    Map params = [uri: "http://${ip}/xled/v1/${path}", contentType: "application/json", timeout: 5]
    if (token) params.headers = ["X-Auth-Token": token]
    if (body != null) {
        params.requestContentType = "application/json"
        params.body = JsonOutput.toJson(body)
    }

    Map result = null
    def handler = { resp -> result = resp.data as Map }
    if (method == "post") httpPost(params, handler)
    else httpGet(params, handler)
    return result
}

// ---------- Groups ----------

// Slaves of the same group share the master id of the group
private List slavesOf(Map master) {
    if (!master.masterId) return []
    return (state.found ?: [:]).values().findAll { Map d ->
        d.role == "slave" && d.masterId == master.masterId
    }.toList()
}

private boolean hiddenAsSlave(Map device) {
    return (groupMode ?: "master") == "master" && device.role == "slave"
}

private Map deviceOptions() {
    Map options = [:]
    (state.found ?: [:]).sort { it.value.name }.each { String dni, Map device ->
        if (hiddenAsSlave(device)) return

        String text = "${device.name} (${device.ip})"
        if (device.model) text += " ${device.model}"
        if (device.leds) text += ", ${device.leds} LEDs"
        if (device.role == "master") text += ", group master of ${slavesOf(device).size()} slave(s)"
        if (device.role == "slave") text += ", group slave"
        if (getChildDevice(dni)) text += " [already added]"
        options[dni] = text
    }
    return options
}

private String memberSummary() {
    List slaves = (state.found ?: [:]).values().findAll { hiddenAsSlave(it) }.toList()
    if (!slaves) return null
    return "Group slaves (controlled through their master): " + slaves.collect { "${it.name} (${it.ip})" }.join(", ")
}

// Tells each master driver which IPs to forward commands to (empty when the option is off)
private void refreshGroupMembers() {
    (state.found ?: [:]).each { String dni, Map device ->
        def child = getChildDevice(dni)
        if (!child || device.role != "master") return

        String ips = fanOut ? slavesOf(device).collect { it.ip }.join(",") : ""
        child.updateSetting("groupMembers", [value: ips, type: "text"])
    }
}

// ---------- Devices ----------

private void createDevices() {
    Map found = state.found ?: [:]
    selectedDevices?.each { String dni ->
        Map device = found[dni]
        if (!device || getChildDevice(dni)) return

        try {
            def child = addChildDevice("ice", "Twinkly Local", dni, [name: "Twinkly Local", label: device.name])
            child.updateSetting("deviceIp", [value: device.ip, type: "text"])
            child.initialize()
            rememberIp(dni, device.ip)
            log.info "Added ${device.name} (${device.ip})"
        } catch (Exception e) {
            log.error "Could not add ${device.name}: ${e.message}. Is the 'Twinkly Local' driver installed?"
        }
    }
}

private void updateChildIps() {
    Map ips = state.childIps ?: [:]
    (state.found ?: [:]).each { String dni, Map device ->
        def child = getChildDevice(dni)
        if (!child || ips[dni] == device.ip) return

        log.info "${device.name} moved to ${device.ip}"
        child.updateSetting("deviceIp", [value: device.ip, type: "text"])
        child.initialize()
        rememberIp(dni, device.ip)
    }
}

private void rememberIp(String dni, String ip) {
    Map ips = state.childIps ?: [:]
    ips[dni] = ip
    state.childIps = ips
}
