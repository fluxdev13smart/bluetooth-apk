# BT Chat

Send messages and files between Android phones over Bluetooth. No internet, no Wi-Fi.

- Find nearby phones, pair and connect in one tap
- Chat, and send photos, videos and files (with accept / decline, progress and cancel)
- Share files to BT Chat from the Android share sheet
- "Read messages aloud" for the car: messages play through your phone, or the car speakers if it's connected over Bluetooth audio
- Share your screen: watch the other phone's screen live (with its sound), and optionally control it. Still only Bluetooth, no Wi-Fi or internet

## Sharing a screen

Either phone can start it: tap **Share my screen** to send yours, or **View their screen** to ask the other phone for theirs. Nothing is sent until the other side taps Watch.

- **Picture:** H.264, at most 960 px on the long side and 15 frames per second. The quality adapts to how fast the Bluetooth link is, so expect a small, slightly delayed picture. It works well for showing an app or a map, less so for fast video.
- **Sound:** what the sharing phone plays is sent in lower quality (16 kHz mono). Android lets apps opt out of this, and some (for example Netflix) do, so those stay silent. Needs the microphone permission, which Android uses for capturing sound.
- **Remote control:** off by default. The person sharing chooses it per share, and it needs **BT Chat remote control** turned on in Settings > Accessibility. If Android calls it a restricted setting, open BT Chat's App info, tap the three dots, and choose Allow restricted settings. It only acts while you are sharing and only on commands from the phone you are sharing with. It reads nothing from your screen.
- **Stopping:** the Stop button in the notification, the Stop chip in Android's own capture indicator, or the chip in the chat all end it. Losing the connection ends it too.
- **Both phones need this version (2.1 or newer).** An older BT Chat on the other side is detected and the share buttons say so, instead of dropping the connection.

Needs Android 10 or newer, installed on both phones. Received files go to Downloads / BT Chat.

Every push to `main` builds the app on GitHub and updates the **latest** release, which holds the APK.
