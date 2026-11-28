import MediaPlayer
import SwiftUI
import UniformTypeIdentifiers

private enum Theme {
    static let bgDeep = Color(red: 0.02, green: 0.03, blue: 0.05)
    static let bgGlowTop = Color(red: 0.04, green: 0.09, blue: 0.15)
    static let panelBg = Color(red: 0.05, green: 0.08, blue: 0.12)
    static let panelElevated = Color(red: 0.07, green: 0.11, blue: 0.17)
    static let panelBorder = Color(red: 0.12, green: 0.18, blue: 0.27)
    static let emerald = Color(red: 0.0, green: 0.96, blue: 0.61)
    static let cyan = Color(red: 0.0, green: 0.85, blue: 1.0)
    static let amber = Color(red: 1.0, green: 0.72, blue: 0.0)
    static let crimson = Color(red: 1.0, green: 0.23, blue: 0.36)
    static let textMuted = Color(red: 0.54, green: 0.61, blue: 0.70)
}

@main
struct RideComApp: App {
    @StateObject private var controller = IntercomController()

    var body: some Scene {
        WindowGroup {
            RootView(controller: controller)
                .preferredColorScheme(.dark)
        }
    }
}

private struct RootView: View {
    @ObservedObject var controller: IntercomController
    @Environment(\.scenePhase) private var scenePhase
    @State private var showSettings = false
    @State private var manualIp = ""

    var body: some View {
        ZStack {
            LinearGradient(
                colors: [Theme.bgGlowTop, Theme.bgDeep, Theme.bgDeep],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()

            if showSettings {
                SettingsView(
                    controller: controller,
                    onBack: {
                        showSettings = false
                        controller.refreshNetwork()
                    }
                )
            } else if controller.active {
                ActiveCallView(controller: controller, onOpenSettings: { showSettings = true })
            } else {
                LobbyView(
                    controller: controller,
                    discovery: controller.discovery,
                    manualIp: $manualIp,
                    onOpenSettings: { showSettings = true }
                )
            }
        }
        .onAppear {
            if manualIp.isEmpty && !controller.lastPeerIp.isEmpty {
                manualIp = controller.lastPeerIp
            }
        }
        .onChange(of: scenePhase) { newPhase in
            if newPhase == .active && !controller.active {
                controller.refreshNetwork()
            }
        }
    }
}

private struct LobbyView: View {
    @ObservedObject var controller: IntercomController
    @ObservedObject var discovery: PeerDiscovery
    @Binding var manualIp: String
    let onOpenSettings: () -> Void

    private var gatewayIp: String? {
        PeerDiscovery.guessHotspotGateway(localIp: controller.localIp)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                // Top Cockpit Header
                HStack(spacing: 12) {
                    Image("RideComLogo")
                        .resizable()
                        .scaledToFill()
                        .frame(width: 46, height: 46)
                        .clipShape(RoundedRectangle(cornerRadius: 13))
                        .overlay(
                            RoundedRectangle(cornerRadius: 13)
                                .stroke(Theme.emerald.opacity(0.55), lineWidth: 1.5)
                        )

                    VStack(alignment: .leading, spacing: 2) {
                        HStack(spacing: 6) {
                            Text("RIDECOM")
                                .font(.system(size: 21, weight: .black))
                                .tracking(1)
                                .foregroundColor(.white)
                            Text("HUD v1.2.3")
                                .font(.system(size: 10, weight: .heavy))
                                .foregroundColor(Theme.cyan)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Theme.cyan.opacity(0.16))
                                .cornerRadius(6)
                        }
                        Text("\(controller.deviceName) • Dual-Stream Intercom")
                            .font(.caption2)
                            .foregroundColor(Theme.textMuted)
                    }
                    Spacer()
                    Button(action: { controller.refreshNetwork() }) {
                        Image(systemName: "arrow.clockwise")
                            .font(.system(size: 16, weight: .bold))
                            .foregroundColor(.white)
                            .frame(width: 38, height: 38)
                            .background(Theme.panelBg)
                            .overlay(Circle().stroke(Theme.panelBorder, lineWidth: 1))
                            .clipShape(Circle())
                    }
                    Button(action: onOpenSettings) {
                        Image(systemName: "gearshape.fill")
                            .font(.system(size: 16, weight: .bold))
                            .foregroundColor(.white)
                            .frame(width: 38, height: 38)
                            .background(Theme.panelBg)
                            .overlay(Circle().stroke(Theme.panelBorder, lineWidth: 1))
                            .clipShape(Circle())
                    }
                }

                // Network Status Pill Card
                HStack(spacing: 12) {
                    ZStack {
                        Circle()
                            .fill((controller.localIp != nil ? Theme.emerald : Theme.crimson).opacity(0.15))
                            .frame(width: 36, height: 36)
                        Image(systemName: "wifi")
                            .font(.system(size: 16, weight: .bold))
                            .foregroundColor(controller.localIp != nil ? Theme.emerald : Theme.crimson)
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        Text(controller.localIp.map { "LOCAL IP • \($0)" } ?? "NO WI-FI / HOTSPOT")
                            .font(.system(size: 13, weight: .heavy))
                            .foregroundColor(.white)
                        Text("UDP :50000 • Zero-Touch Broadcast + Dual Redundancy")
                            .font(.caption2)
                            .foregroundColor(Theme.textMuted)
                    }
                    Spacer()
                    Text(controller.localIp != nil ? "ONLINE" : "OFFLINE")
                        .font(.system(size: 10, weight: .black))
                        .foregroundColor(controller.localIp != nil ? Theme.emerald : Theme.crimson)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background((controller.localIp != nil ? Theme.emerald : Theme.crimson).opacity(0.18))
                        .clipShape(Capsule())
                }
                .padding(13)
                .background(Theme.panelBg)
                .overlay(
                    RoundedRectangle(cornerRadius: 16)
                        .stroke((controller.localIp != nil ? Theme.emerald : Theme.crimson).opacity(0.38), lineWidth: 1)
                )
                .cornerRadius(16)

                if let err = controller.errorMessage {
                    Text(err)
                        .font(.caption.bold())
                        .foregroundColor(Theme.crimson)
                        .padding(12)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Theme.crimson.opacity(0.14))
                        .overlay(RoundedRectangle(cornerRadius: 12).stroke(Theme.crimson.opacity(0.5), lineWidth: 1))
                        .cornerRadius(12)
                }

                // Hero Card: 1-Tap Zero-Touch Auto Intercom
                VStack(alignment: .leading, spacing: 12) {
                    HStack(spacing: 12) {
                        ZStack {
                            RoundedRectangle(cornerRadius: 12)
                                .fill(Theme.emerald.opacity(0.18))
                                .frame(width: 44, height: 44)
                            Image(systemName: "dot.radiowaves.left.and.right")
                                .font(.system(size: 22, weight: .bold))
                                .foregroundColor(Theme.emerald)
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            Text("ZERO-TOUCH AUTO INTERCOM")
                                .font(.system(size: 15, weight: .black))
                                .foregroundColor(.white)
                            Text("Auto-discovers & links with any rider on this Hotspot")
                                .font(.caption)
                                .foregroundColor(Theme.textMuted)
                        }
                    }

                    Button(action: { controller.start(targetIp: nil) }) {
                        HStack(spacing: 8) {
                            Image(systemName: "antenna.radiowaves.left.and.right")
                            Text("START RIDE INTERCOM")
                                .font(.system(size: 15, weight: .black))
                        }
                        .foregroundColor(.black)
                        .frame(maxWidth: .infinity)
                        .frame(height: 52)
                        .background(Theme.emerald)
                        .cornerRadius(14)
                    }
                }
                .padding(16)
                .background(
                    LinearGradient(
                        colors: [Color(red: 0.03, green: 0.16, blue: 0.11), Color(red: 0.05, green: 0.10, blue: 0.15)],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    )
                )
                .overlay(RoundedRectangle(cornerRadius: 20).stroke(Theme.emerald.opacity(0.55), lineWidth: 1.5))
                .cornerRadius(20)

                // 2-Column Quick-Link Grid
                if !controller.lastPeerIp.isEmpty || gatewayIp != nil {
                    HStack(spacing: 10) {
                        if !controller.lastPeerIp.isEmpty {
                            Button(action: { controller.start(targetIp: controller.lastPeerIp, expectedPeerName: controller.lastPeerName) }) {
                                VStack(alignment: .leading, spacing: 4) {
                                    HStack {
                                        Image(systemName: "clock.arrow.circlepath")
                                            .font(.caption.bold())
                                            .foregroundColor(Theme.cyan)
                                        Spacer()
                                        Text("RECONNECT")
                                            .font(.system(size: 9, weight: .black))
                                            .foregroundColor(Theme.cyan)
                                    }
                                    Text(controller.lastPeerName.isEmpty ? "Last Rider" : controller.lastPeerName)
                                        .font(.subheadline.bold())
                                        .foregroundColor(.white)
                                        .lineLimit(1)
                                    Text(controller.lastPeerIp)
                                        .font(.caption2)
                                        .foregroundColor(Theme.textMuted)
                                }
                                .padding(13)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .background(Theme.panelBg)
                                .overlay(RoundedRectangle(cornerRadius: 15).stroke(Theme.cyan.opacity(0.45), lineWidth: 1))
                                .cornerRadius(15)
                            }
                        }

                        if let gw = gatewayIp {
                            Button(action: { controller.start(targetIp: gw) }) {
                                VStack(alignment: .leading, spacing: 4) {
                                    HStack {
                                        Image(systemName: "wifi.router")
                                            .font(.caption.bold())
                                            .foregroundColor(Theme.emerald)
                                        Spacer()
                                        Text("HOTSPOT HOST")
                                            .font(.system(size: 9, weight: .black))
                                            .foregroundColor(Theme.emerald)
                                    }
                                    Text("Join Host")
                                        .font(.subheadline.bold())
                                        .foregroundColor(.white)
                                        .lineLimit(1)
                                    Text(gw)
                                        .font(.caption2)
                                        .foregroundColor(Theme.textMuted)
                                }
                                .padding(13)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .background(Theme.panelBg)
                                .overlay(RoundedRectangle(cornerRadius: 15).stroke(Theme.emerald.opacity(0.45), lineWidth: 1))
                                .cornerRadius(15)
                            }
                        }
                    }
                }

                // Nearby Riders Radar Section
                HStack {
                    Text("NEARBY RIDERS RADAR")
                        .font(.system(size: 11, weight: .black))
                        .tracking(1.1)
                        .foregroundColor(Theme.textMuted)
                    Spacer()
                    Text("\(discovery.peers.count) FOUND")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundColor(discovery.peers.isEmpty ? Theme.textMuted : Theme.emerald)
                }

                if discovery.peers.isEmpty {
                    HStack(spacing: 10) {
                        Image(systemName: "dot.radiowaves.Forward")
                            .foregroundColor(Theme.textMuted)
                        Text("Scanning local subnet via Bonjour & UDP Beacon...")
                            .font(.caption)
                            .foregroundColor(Theme.textMuted)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(14)
                    .background(Theme.panelBg)
                    .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.panelBorder, lineWidth: 1))
                    .cornerRadius(14)
                } else {
                    ForEach(discovery.peers) { peer in
                        Button(action: { controller.start(targetIp: peer.host, expectedPeerName: peer.name) }) {
                            HStack {
                                Circle()
                                    .fill(Theme.emerald)
                                    .frame(width: 9, height: 9)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(peer.name)
                                        .font(.subheadline.bold())
                                        .foregroundColor(.white)
                                    Text("\(peer.host):\(peer.port)")
                                        .font(.caption2)
                                        .foregroundColor(Theme.textMuted)
                                }
                                Spacer()
                                Text("LINK")
                                    .font(.system(size: 11, weight: .black))
                                    .foregroundColor(.black)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(Theme.emerald)
                                    .cornerRadius(8)
                            }
                            .padding(14)
                            .background(Theme.panelElevated)
                            .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.emerald.opacity(0.5), lineWidth: 1))
                            .cornerRadius(14)
                        }
                    }
                }

                // Direct IP Bar
                HStack(spacing: 8) {
                    TextField("Direct Rider IP (e.g. 192.168.43.1)", text: $manualIp)
                        .keyboardType(.numbersAndPunctuation)
                        .padding(12)
                        .background(Theme.bgDeep)
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(Theme.panelBorder, lineWidth: 1))
                        .cornerRadius(10)
                        .foregroundColor(.white)

                    Button(action: {
                        let trimmed = manualIp.trimmingCharacters(in: .whitespacesAndNewlines)
                        if !trimmed.isEmpty { controller.start(targetIp: trimmed) }
                    }) {
                        Text("JOIN")
                            .font(.subheadline.weight(.black))
                            .foregroundColor(.black)
                            .padding(.horizontal, 18)
                            .frame(height: 44)
                            .background(Theme.cyan)
                            .cornerRadius(10)
                    }
                }
                .padding(12)
                .background(Theme.panelBg)
                .overlay(RoundedRectangle(cornerRadius: 16).stroke(Theme.panelBorder, lineWidth: 1))
                .cornerRadius(16)
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
        }
    }
}

private struct ActiveCallView: View {
    @ObservedObject var controller: IntercomController
    let onOpenSettings: () -> Void
    @State private var showMusicPicker = false
    @State private var showLibraryPicker = false

    private var normLevel: CGFloat {
        CGFloat(min(max((controller.inputLevelDb + 70) / 70, 0), 1))
    }

    private var normGate: CGFloat {
        CGFloat(min(max((controller.effectiveGateDb + 70) / 70, 0), 1))
    }

    private var isAlwaysOpen: Bool {
        controller.voxThresholdDb <= -68.0
    }

    private var isTransmitting: Bool {
        !controller.muted && (controller.pttMode ? controller.pttPressed : controller.voxOpen)
    }

    private var ringColor: Color {
        if controller.muted { return Theme.crimson }
        if isTransmitting { return Theme.emerald }
        if controller.pttMode { return Theme.cyan }
        return Color(red: 0.16, green: 0.28, blue: 0.23)
    }

    private var buttonGradient: RadialGradient {
        if controller.muted {
            return RadialGradient(colors: [Color(red: 0.26, green: 0.09, blue: 0.13), Color(red: 0.10, green: 0.05, blue: 0.07)], center: .center, startRadius: 10, endRadius: 95)
        }
        if controller.pttMode {
            return controller.pttPressed
                ? RadialGradient(colors: [Theme.emerald, Color(red: 0.0, green: 0.48, blue: 0.26)], center: .center, startRadius: 10, endRadius: 95)
                : RadialGradient(colors: [Color(red: 0.09, green: 0.15, blue: 0.23), Theme.panelBg], center: .center, startRadius: 10, endRadius: 95)
        }
        return isTransmitting
            ? RadialGradient(colors: [Theme.emerald, Color(red: 0.02, green: 0.26, blue: 0.17)], center: .center, startRadius: 10, endRadius: 95)
            : RadialGradient(colors: [Color(red: 0.07, green: 0.17, blue: 0.13), Color(red: 0.04, green: 0.09, blue: 0.07)], center: .center, startRadius: 10, endRadius: 95)
    }

    private var buttonLabel: String {
        if controller.muted { return "MIC MUTED" }
        if controller.pttMode { return controller.pttPressed ? "TALKING" : "HOLD TO TALK" }
        if isAlwaysOpen { return "ALWAYS OPEN" }
        return controller.voxOpen ? "LIVE • VOX" : "STANDBY MIC"
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 12) {
                // Top HUD Header
                HStack {
                    HStack(spacing: 10) {
                        Circle()
                            .fill(controller.peerConnected ? Theme.emerald : Theme.amber)
                            .frame(width: 12, height: 12)
                        VStack(alignment: .leading, spacing: 2) {
                            HStack(spacing: 6) {
                                Text(controller.peerConnected ? (controller.peerName.isEmpty ? "RIDER LINKED" : controller.peerName) : "SCANNING RIDER...")
                                    .font(.system(size: 18, weight: .black))
                                    .foregroundColor(.white)
                                    .lineLimit(1)
                                if controller.remoteMusicPlaying || controller.musicPlaying {
                                    Text("MUSIC LIVE")
                                        .font(.system(size: 9, weight: .black))
                                        .foregroundColor(Theme.cyan)
                                        .padding(.horizontal, 7)
                                        .padding(.vertical, 2)
                                        .background(Theme.cyan.opacity(0.2))
                                        .clipShape(Capsule())
                                }
                            }
                            Text(controller.peerIp.isEmpty ? "Auto-Link Broadcast on UDP :50000" : controller.peerIp)
                                .font(.caption2)
                                .foregroundColor(Theme.textMuted)
                        }
                    }
                    Spacer()
                    Button(action: onOpenSettings) {
                        Image(systemName: "gearshape.fill")
                            .font(.system(size: 16, weight: .bold))
                            .foregroundColor(.white)
                            .frame(width: 38, height: 38)
                            .background(Theme.panelBg)
                            .overlay(Circle().stroke(Theme.panelBorder, lineWidth: 1))
                            .clipShape(Circle())
                    }
                }

                // 4-Cell Telemetry HUD Strip
                HStack {
                    HudMetricCell(title: "PING", value: "\(controller.rttMs) ms", color: controller.rttMs > 0 && controller.rttMs <= 60 ? Theme.emerald : .white)
                    Spacer()
                    Rectangle().fill(Theme.panelBorder).frame(width: 1, height: 24)
                    Spacer()
                    HudMetricCell(title: "LOSS", value: String(format: "%.1f%%", controller.packetLossPct), color: controller.packetLossPct < 3 ? Theme.emerald : Theme.amber)
                    Spacer()
                    Rectangle().fill(Theme.panelBorder).frame(width: 1, height: 24)
                    Spacer()
                    HudMetricCell(title: "BUFFER", value: "\(controller.bufferMs) ms", color: Theme.cyan)
                    Spacer()
                    Rectangle().fill(Theme.panelBorder).frame(width: 1, height: 24)
                    Spacer()
                    HudMetricCell(title: "AUDIO", value: controller.audioRoute.rawValue, color: .white)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(Theme.panelBg)
                .overlay(RoundedRectangle(cornerRadius: 16).stroke(Theme.panelBorder, lineWidth: 1))
                .cornerRadius(16)

                // Centerpiece Dual-Ring Tactical HUD Orb
                ZStack {
                    if isTransmitting {
                        Circle()
                            .fill(Theme.emerald.opacity(0.16))
                            .frame(width: 200, height: 200)
                            .scaleEffect(1.0 + normLevel * 0.14)
                            .animation(.easeOut(duration: 0.09), value: normLevel)
                    }

                    // Outer dB Gauge Ring
                    Circle()
                        .trim(from: 0, to: 0.75)
                        .stroke(Theme.panelBorder, style: StrokeStyle(lineWidth: 6, lineCap: .round))
                        .frame(width: 196, height: 196)
                        .rotationEffect(.degrees(135))

                    Circle()
                        .trim(from: 0, to: 0.75 * normLevel)
                        .stroke(ringColor, style: StrokeStyle(lineWidth: 6, lineCap: .round))
                        .frame(width: 196, height: 196)
                        .rotationEffect(.degrees(135))
                        .animation(.easeOut(duration: 0.08), value: normLevel)

                    Circle()
                        .fill(buttonGradient)
                        .frame(width: 172, height: 172)
                        .overlay(
                            Circle().stroke(ringColor, lineWidth: 2)
                        )

                    VStack(spacing: 4) {
                        Image(systemName: controller.muted ? "mic.slash.fill" : "mic.fill")
                            .font(.system(size: 48))
                            .foregroundColor(.white)
                        Text(buttonLabel)
                            .font(.system(size: 15, weight: .black))
                            .foregroundColor(.white)
                        Text(controller.pttMode ? "Press & Hold Orb" : "\(Int(controller.inputLevelDb)) dB • Tap to Mute")
                            .font(.caption2)
                            .foregroundColor(.white.opacity(0.75))
                    }
                }
                .frame(height: 212)
                .contentShape(Circle())
                .onTapGesture {
                    if !controller.pttMode {
                        controller.toggleMute()
                    }
                }
                .simultaneousGesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { _ in
                            if controller.pttMode && !controller.pttPressed {
                                controller.setPttPressed(true)
                            }
                        }
                        .onEnded { _ in
                            if controller.pttMode {
                                controller.setPttPressed(false)
                            }
                        }
                )

                // Mode Switcher
                Picker("Mode", selection: Binding(
                    get: { controller.pttMode },
                    set: { controller.setPttMode($0) }
                )) {
                    Text("Open Mic (VOX)").tag(false)
                    Text("Push-To-Talk (PTT)").tag(true)
                }
                .pickerStyle(.segmented)

                // Unified Wind-Killer DSP & Smart VOX Deck
                VStack(spacing: 10) {
                    HStack {
                        HStack(spacing: 5) {
                            Image(systemName: "wind")
                                .font(.caption.bold())
                                .foregroundColor(Theme.cyan)
                            Text("WIND-KILLER DSP")
                                .font(.system(size: 12, weight: .black))
                                .foregroundColor(.white)
                        }
                        Spacer()
                        Text("Wind Floor: \(Int(controller.noiseFloorDb)) dB")
                            .font(.caption2.bold())
                            .foregroundColor(Theme.cyan)
                    }

                    HStack(spacing: 6) {
                        ForEach(WindMode.allCases) { mode in
                            let selected = controller.windMode == mode
                            Button(action: { controller.windMode = mode }) {
                                Text(mode.shortLabel)
                                    .font(.caption.bold())
                                    .foregroundColor(selected ? .black : Theme.textMuted)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 8)
                                    .background(selected ? Theme.cyan : Theme.bgDeep)
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 10)
                                            .stroke(selected ? Theme.cyan : Theme.panelBorder, lineWidth: 1)
                                    )
                                    .cornerRadius(10)
                            }
                        }
                    }

                    if !controller.pttMode {
                        HStack {
                            Text(isAlwaysOpen ? "VOX Gate: ALWAYS OPEN (No Cut)" : (controller.windMode == .off ? "Manual Gate: \(Int(controller.voxThresholdDb)) dB" : "Smart Gate: \(Int(controller.effectiveGateDb)) dB"))
                                .font(.caption.bold())
                                .foregroundColor(isAlwaysOpen ? Theme.emerald : .white)
                            Spacer()
                            Text("Mic: \(Int(controller.inputLevelDb)) dB")
                                .font(.caption.bold())
                                .foregroundColor(controller.voxOpen ? Theme.emerald : Theme.textMuted)
                        }

                        SegmentedLedBar(
                            levelFraction: normLevel,
                            gateFraction: isAlwaysOpen ? 0 : normGate,
                            isGateOpen: controller.voxOpen
                        )

                        Slider(value: $controller.voxThresholdDb, in: -70 ... -10)
                            .tint(Theme.emerald)
                    }
                }
                .padding(14)
                .background(Theme.panelBg)
                .overlay(
                    RoundedRectangle(cornerRadius: 16)
                        .stroke(controller.windMode != .off ? Theme.cyan.opacity(0.4) : Theme.panelBorder, lineWidth: 1)
                )
                .cornerRadius(16)

                // RideDJ Shared Music Card
                VStack(spacing: 8) {
                    HStack {
                        ZStack {
                            RoundedRectangle(cornerRadius: 10)
                                .fill(Theme.cyan.opacity(0.15))
                                .frame(width: 36, height: 36)
                            Image(systemName: controller.musicPlaying ? "waveform" : "music.note")
                                .foregroundColor(Theme.cyan)
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            Text(controller.musicLoaded ? controller.musicTrackTitle : "SHARE MUSIC (RideDJ)")
                                .font(.caption.weight(.heavy))
                                .foregroundColor(.white)
                                .lineLimit(1)
                            Text(controller.musicLoaded ? "Dedicated 40kbps music stream • Auto-ducks on voice" : "Apple Music Library or Files (.mp3 / .m4a)")
                                .font(.caption2)
                                .foregroundColor(Theme.textMuted)
                        }
                        Spacer()
                        if !controller.musicLoaded {
                            HStack(spacing: 6) {
                                Button(action: { showLibraryPicker = true }) {
                                    Text("LIBRARY")
                                        .font(.system(size: 11, weight: .black))
                                        .foregroundColor(.black)
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(Theme.cyan)
                                        .cornerRadius(8)
                                }
                                Button(action: { showMusicPicker = true }) {
                                    Text("FILES")
                                        .font(.system(size: 11, weight: .black))
                                        .foregroundColor(Theme.cyan)
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(Theme.cyan.opacity(0.16))
                                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(Theme.cyan.opacity(0.55), lineWidth: 1))
                                        .cornerRadius(8)
                                }
                            }
                        } else {
                            HStack(spacing: 12) {
                                Button(action: { controller.toggleMusicPlayPause() }) {
                                    Image(systemName: controller.musicPlaying ? "pause.fill" : "play.fill")
                                        .foregroundColor(Theme.cyan)
                                }
                                Button(action: { controller.stopMusic() }) {
                                    Image(systemName: "xmark")
                                        .foregroundColor(Theme.textMuted)
                                }
                            }
                        }
                    }

                    if controller.musicLoaded {
                        HStack {
                            Text("Mix \(Int(controller.musicVolume * 100))%")
                                .font(.caption2.bold())
                                .foregroundColor(Theme.cyan)
                            Slider(value: $controller.musicVolume, in: 0.10 ... 1.50)
                                .tint(Theme.cyan)
                        }
                    }
                }
                .padding(14)
                .background(Theme.panelBg)
                .overlay(RoundedRectangle(cornerRadius: 16).stroke(controller.musicPlaying ? Theme.cyan.opacity(0.55) : Theme.panelBorder, lineWidth: 1))
                .cornerRadius(16)

                // Bottom Action Dock
                HStack(spacing: 10) {
                    Button(action: { controller.toggleAudioRoute() }) {
                        Label(controller.preferBluetooth ? "BT Helmet" : "Speaker",
                              systemImage: controller.preferBluetooth ? "headphones" : "speaker.wave.2.fill")
                            .font(.subheadline.weight(.heavy))
                            .foregroundColor(.white)
                            .frame(maxWidth: .infinity)
                            .frame(height: 52)
                            .background(Theme.panelBg)
                            .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.panelBorder, lineWidth: 1))
                            .cornerRadius(14)
                    }

                    Button(action: { controller.stop() }) {
                        Label("END RIDE", systemImage: "phone.down.fill")
                            .font(.subheadline.weight(.black))
                            .foregroundColor(.white)
                            .frame(maxWidth: .infinity)
                            .frame(height: 52)
                            .background(Theme.crimson)
                            .cornerRadius(14)
                    }
                }
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
        }
        .fileImporter(
            isPresented: $showMusicPicker,
            allowedContentTypes: [.audio],
            allowsMultipleSelection: false
        ) { result in
            if case let .success(urls) = result, let url = urls.first {
                controller.loadMusic(url: url)
            }
        }
        .sheet(isPresented: $showLibraryPicker) {
            AppleMusicPickerView { url, title in
                controller.loadMusic(url: url, customTitle: title)
            } onProtectedItem: {
                controller.errorMessage = "Selected Apple Music track is DRM-protected or in iCloud. Download an unprotected song or pick via FILES."
            }
        }
    }
}

private struct SegmentedLedBar: View {
    let levelFraction: CGFloat
    let gateFraction: CGFloat
    let isGateOpen: Bool

    private let segments = 24

    var body: some View {
        let activeCount = Int(levelFraction * CGFloat(segments))
        let gateIdx = min(max(Int(gateFraction * CGFloat(segments - 1)), 0), segments - 1)

        HStack(spacing: 3) {
            ForEach(0..<segments, id: \.self) { i in
                let isGateMarker = (i == gateIdx && gateFraction > 0.02)
                let isLit = i < activeCount
                let color: Color = {
                    if isGateMarker { return Theme.amber }
                    if !isLit { return Theme.panelBorder.opacity(0.55) }
                    if i > 19 { return Theme.cyan }
                    return isGateOpen ? Theme.emerald : Color.blue
                }()
                RoundedRectangle(cornerRadius: 2)
                    .fill(color)
                    .frame(height: 10)
            }
        }
    }
}

private struct SettingsView: View {
    @ObservedObject var controller: IntercomController
    let onBack: () -> Void

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 12) {
                    Button(action: onBack) {
                        Image(systemName: "chevron.left")
                            .font(.system(size: 16, weight: .bold))
                            .foregroundColor(.white)
                            .frame(width: 40, height: 40)
                            .background(Theme.panelBg)
                            .overlay(Circle().stroke(Theme.panelBorder, lineWidth: 1))
                            .clipShape(Circle())
                    }
                    Text("COCKPIT SETTINGS")
                        .font(.system(size: 20, weight: .black))
                        .foregroundColor(.white)
                    Spacer()
                }

                VStack(alignment: .leading, spacing: 6) {
                    Text("RIDER CALLSIGN / DISPLAY NAME")
                        .font(.system(size: 11, weight: .black))
                        .foregroundColor(Theme.textMuted)
                    TextField("Rider Name", text: $controller.deviceName)
                        .padding(12)
                        .background(Theme.panelBg)
                        .overlay(RoundedRectangle(cornerRadius: 12).stroke(Theme.panelBorder, lineWidth: 1))
                        .cornerRadius(12)
                        .foregroundColor(.white)
                }

                Toggle(isOn: $controller.audioCuesEnabled) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("In-Helmet Audio Chimes")
                            .font(.subheadline.bold())
                            .foregroundColor(.white)
                        Text("Play synthesized tone on connect, disconnect & mute")
                            .font(.caption)
                            .foregroundColor(Theme.textMuted)
                    }
                }
                .tint(Theme.emerald)
                .padding(14)
                .background(Theme.panelBg)
                .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.panelBorder, lineWidth: 1))
                .cornerRadius(14)

                VStack(alignment: .leading, spacing: 8) {
                    Text("JITTER BUFFER PROFILE")
                        .font(.system(size: 11, weight: .black))
                        .foregroundColor(Theme.textMuted)
                    ForEach(JitterPreset.allCases) { preset in
                        let selected = controller.jitterPreset == preset
                        Button(action: { controller.jitterPreset = preset }) {
                            HStack {
                                Text(preset.rawValue)
                                    .foregroundColor(.white)
                                    .fontWeight(selected ? .heavy : .regular)
                                Spacer()
                                if selected {
                                    Text("ACTIVE")
                                        .font(.caption2.weight(.black))
                                        .foregroundColor(Theme.emerald)
                                }
                            }
                            .padding(14)
                            .background(selected ? Theme.emerald.opacity(0.14) : Theme.panelBg)
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(selected ? Theme.emerald : Theme.panelBorder, lineWidth: 1))
                            .cornerRadius(12)
                        }
                    }
                }

                VStack(alignment: .leading, spacing: 8) {
                    Text("VOICE OPUS BITRATE (DUAL-REDUNDANT)")
                        .font(.system(size: 11, weight: .black))
                        .foregroundColor(Theme.textMuted)
                    HStack(spacing: 8) {
                        ForEach([16, 24, 32], id: \.self) { kbps in
                            let selected = controller.bitrateKbps == kbps
                            Button(action: { controller.bitrateKbps = kbps }) {
                                Text("\(kbps) kbps")
                                    .font(.subheadline.weight(.heavy))
                                    .foregroundColor(selected ? .black : .white)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 12)
                                    .background(selected ? Theme.emerald : Theme.panelBg)
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 12)
                                            .stroke(selected ? Theme.emerald : Theme.panelBorder, lineWidth: 1)
                                    )
                                    .cornerRadius(12)
                            }
                        }
                    }
                }

                Text("RideCom HUD v1.2.4 • Dual-Stream Music + Wind-Killer DSP")
                    .font(.caption2)
                    .foregroundColor(Theme.textMuted)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.top, 12)
            }
            .padding(20)
        }
    }
}

private struct AppleMusicPickerView: UIViewControllerRepresentable {
    let onPicked: (URL, String) -> Void
    let onProtectedItem: () -> Void
    @Environment(\.dismiss) private var dismiss

    func makeCoordinator() -> Coordinator {
        Coordinator(parent: self)
    }

    func makeUIViewController(context: Context) -> MPMediaPickerController {
        let picker = MPMediaPickerController(mediaTypes: .music)
        picker.allowsPickingMultipleItems = false
        picker.showsCloudItems = false
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ uiViewController: MPMediaPickerController, context: Context) {}

    final class Coordinator: NSObject, MPMediaPickerControllerDelegate {
        let parent: AppleMusicPickerView

        init(parent: AppleMusicPickerView) {
            self.parent = parent
        }

        func mediaPicker(_ mediaPicker: MPMediaPickerController, didPickMediaItems mediaItemCollection: MPMediaItemCollection) {
            parent.dismiss()
            guard let item = mediaItemCollection.items.first else { return }
            if let url = item.assetURL, !item.hasProtectedAsset {
                let song = item.title ?? "Track"
                let artist = item.artist ?? ""
                let label = artist.isEmpty ? song : "\(song) • \(artist)"
                parent.onPicked(url, label)
            } else {
                parent.onProtectedItem()
            }
        }

        func mediaPickerDidCancel(_ mediaPicker: MPMediaPickerController) {
            parent.dismiss()
        }
    }
}

private struct HudMetricCell: View {
    let title: String
    let value: String
    let color: Color

    var body: some View {
        VStack(spacing: 2) {
            Text(title)
                .font(.system(size: 9, weight: .black))
                .tracking(0.8)
                .foregroundColor(Theme.textMuted)
            Text(value)
                .font(.caption.weight(.heavy))
                .foregroundColor(color)
        }
    }
}
