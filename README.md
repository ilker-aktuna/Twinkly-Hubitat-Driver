# Twinkly Local Driver for Hubitat

A Hubitat Elevation driver to control [Twinkly](https://twinkly.com) lights directly over your local network.

It uses the community-documented [Twinkly REST API](https://xled-docs.readthedocs.io/en/latest/rest_api.html).

## Features

- On / Off
- Brightness
- Color (requires Twinkly firmware 2.7.1 or newer)
- Effects: built-in effects and movies uploaded to the device
- Mode selection: `off`, `color`, `effect`, `movie`, `demo`, `playlist`
- Temporary color flash for notifications, then restore of the previous state
- Current effect stays in sync with changes made in the Twinkly app (on refresh)
- Device info (model, LED count, firmware version) on the device page
- Periodic status refresh
- No username or password needed

## Requirements

- A Hubitat Elevation hub
- A Twinkly device on a network the hub can reach
- A fixed IP address for the Twinkly device (a DHCP reservation is recommended)

## Installation

1. In Hubitat, go to **Drivers Code** → **New Driver**.
2. Paste the contents of [`twinkly-hubitat-driver.groovy`](twinkly-hubitat-driver.groovy) and click **Save**.
3. Go to **Devices** → **Add Device** → **Virtual**.
4. Create a device and select **Twinkly Local** as its type.
5. Enter the Twinkly IP address in **Preferences** and save.
6. Click **Refresh**. The `connection` attribute should show `online`.

For multiple Twinkly devices, create one Hubitat device for each.

## Preferences

| Setting | Description | Default |
|---|---|---|
| Twinkly IP address | Local IP of the device | (required) |
| Mode used by 'On' | `last` restores the previous mode, or pick a fixed one | `last` |
| Polling interval (minutes) | `0` (disabled), `1`, `5`, `10` or `30` | `5` |
| Debug logging | Turns off automatically 30 minutes after saving preferences | on |

## Usage

The device works with Dashboards, Rule Machine and other Hubitat apps.

| Command | Description |
|---|---|
| `on` / `off` | Turn the lights on or off |
| `setLevel` | Set brightness (0–100) |
| `setColor`, `setHue`, `setSaturation` | Set a static color |
| `setEffect`, `setNextEffect`, `setPreviousEffect` | Select an effect or movie |
| `setEffectByName` | Select an effect or movie by its name |
| `flashColor` | Show a color for a while, then restore the previous state (firmware 2.7.1+) |
| `setTwinklyMode` | Switch the operation mode directly |
| `refresh` | Read the current state from the device |

Effect numbers and names are listed in the `lightEffects` attribute. Uploaded movies keep their own names, built-in effects are named `Effect 1`, `Effect 2`, and so on.

### Notifications

`flashColor(color, seconds, level)` is useful in Rule Machine, for example to light up red for 10 seconds when the doorbell rings. In Rule Machine, run it as a custom action.

- Colors: `red`, `orange`, `yellow`, `green`, `cyan`, `blue`, `purple`, `pink`, `white`
- Defaults: 10 seconds, brightness 100

## Troubleshooting

- **`connection` is `offline`:** Check the IP address and make sure the hub can reach the device.
- **Color does not change:** Check the firmware version at `http://<device-ip>/xled/v1/fw/version`.
- **Twinkly app loses its session:** Logging in from one client can invalidate the other's token. The driver reconnects on its own. If the app is affected, set polling to `0`.

## Disclaimer

This is an unofficial project, not affiliated with or endorsed by Twinkly or Hubitat. The API is not officially published and may change with firmware updates.
