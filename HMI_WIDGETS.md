# Operator widgets — reference

All operator widgets live in the symbol catalogue under **Operator Controls**. Every one of them is resizable
(grid width × height) and is edited in *Properties* (double-click). Options are stored as ordinary symbol
properties, so existing projects open unchanged and an option left at its default is not stored at all.

## Widgets

| Widget | Purpose | Tag | Writes? |
|---|---|---|---|
| `TextLabel` | text with live values (templates, below) | `ValueTag`…`Value6Tag` for `%` placeholders (optional) | no |
| `NumericReadout` | boxed number | `ValueTag` | no |
| `NumericSetpoint` | boxed number, click to enter a value | `ValueTag` | yes (optional min/max limit) |
| `Slider` | drag a value along a track | `ValueTag` | yes |
| `ToggleSwitch` | on/off switch | `ValueTag` | yes |
| `PushButton` | toggle or momentary button | `RunTag` | yes |
| `SelectorSwitch`, `EStopMushroom` | 3-position selector, e-stop | `RunTag` | yes |
| `PilotLamp` | lamp | `RunTag` | no |
| `StateIndicator` | text + colour chosen by value (Stopped / Running / Fault …) | `ValueTag` | no |
| `BarGraph` | vertical or horizontal bar | `ValueTag` | no |
| `Gauge` | 270° arc gauge | `ValueTag` | no |
| `TrendChart` | scrolling trend | `ValueTag` | no |

## Appearance options

| Property | Meaning | Applies to |
|---|---|---|
| `TextColor` | text colour (`#RRGGBB`) | all text widgets |
| `BackColor` | background / OFF colour / track colour | most |
| `BorderColor` | border / gauge track colour | most |
| `AccentColor` | bar, gauge value, slider fill, switch ON, trend line | Bar, Gauge, Slider, Toggle, Trend |
| `FontSize` | design points at 100 % zoom; `0` = automatic | text widgets |
| `Bold` | `true` / `false`; empty = widget default | text widgets |
| `Align` | `left` / `center` / `right` | TextLabel, Numeric*, StateIndicator, BarGraph |
| `Decimals` | fixed number of decimals; empty = automatic | numeric widgets |
| `EngineeringUnits` | unit appended to the value | numeric widgets |
| `Min`, `Max` | scale | Bar, Gauge, Slider, Trend, NumericSetpoint |
| `Orientation` | `horizontal` / `vertical` | BarGraph (default vertical), Slider (default horizontal) |
| `ShowValue` | show the number | BarGraph (default off on desktop, on on web), Gauge, Slider |
| `Step` | slider values snap to this step | Slider |
| `Clamp` | NumericSetpoint rejects values outside `Min..Max` | NumericSetpoint |
| `OnText`, `OffText` | captions | PushButton, ToggleSwitch |
| `Template` | text with tags | TextLabel |
| `States` | value → text/colour table | StateIndicator |

Alarm/fault colouring (warning orange, fault red) still overrides the chosen colours — that is intended.

## Text with tags (`TextLabel`)

```
The current temperature is: %s degrees
Temperature {{ SHT40.Tmp | 1, unit }} / humidity {{ SHT40.Hum | 0 }} %%RH
```

| Syntax | Result |
|---|---|
| `%s` | next bound tag, automatic decimals |
| `%d`, `%f0` | next bound tag, no decimals |
| `%f1`, `%f2` … | next bound tag, 1, 2 … decimals (`%.2f` works too) |
| `{{ Tag.Name }}` | any tag by name |
| `{{ Tag.Name \| 1 }}` | 1 decimal |
| `{{ Tag.Name \| 1, unit }}` | 1 decimal + engineering unit (`unit` alone: automatic decimals + unit) |
| `%%` | a literal `%` |

**Several values in one label:** bind more tags in Properties — `ValueTag`, `Value2Tag` … `Value6Tag`.
Each `%` placeholder takes the next tag in order, so `Temp %f0 °C, Humidity: %f1 %%RH` with `ValueTag` = temperature
and `Value2Tag` = humidity shows `Temp 21 °C, Humidity: 40.2 %RH`. `{{ Tag.Name }}` can be mixed in and does not
use up a placeholder. A placeholder without a bound tag prints `---` and the export warns.

BOOL tags print `ON` / `OFF`. A tag without data prints `---`. A malformed `{{` stays as plain text.
Automatic decimals: FLOAT → 1 decimal, INT/LONG → whole number.

## Multi-state text (`StateIndicator`)

One entry per line or separated by `;`: `value=Text:#RRGGBB`. The colour is optional. `*` matches any other value;
`on`/`off`/`true`/`false` are accepted as values.

```
0=Stopped:#8F98A3
1=Running:#2ECC71
2=Fault:#E53935
*=Unknown:#F29100
```

## Desktop vs. Web HMI

- Both read the same properties. `TextTemplate` and `WidgetStyle` are shared Java code; the web page receives
  the template already compiled.
- **Web:** a widget with any appearance option (or any of the new widget types) is drawn by the page itself.
  Untouched classic widgets are still replaced by the richer downloaded renderer (CDN) when it is available.
- **Slider** on the web sends a value at most every ~100 ms while dragging and once on release; it needs the PIN
  like every other write.
- The static **Text** shape (Graphics) is still plain text. Use `TextLabel` for anything live.
- The page text colour fix: symbol-library text is no longer overridden by the page stylesheet
  (`.libsym text{fill:inherit}` in `hmi.css` and in the CDN bundle).
