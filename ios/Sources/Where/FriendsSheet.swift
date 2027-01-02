import Shared
import SwiftUI

struct FriendsSheet: View {
    @Binding var displayName: String
    let friends: [Shared.FriendEntry]
    let pendingInvites: [Shared.PendingInviteView]
    let pausedFriendIds: Set<String>
    var friendExpiresAt: [String: Int64] = [:]
    let onTogglePause: (String) -> Void
    let onCancelInvite: (Shared.PendingInviteView) -> Void
    let onCreateInvite: () -> Void
    let onScanQr: () -> Void
    let onRename: (String, String) -> Void
    let onRemove: (String) -> Void
    var onSetFriendExpiry: (String, Int64?) -> Void = { _, _ in }
    let onZoomTo: (String) -> Void
    var diagnosticLog: [String] = []

    /// "1.34 (64) · <commit>", to tie what's installed to its source (see project.yml).
    static var buildDescription: String {
        let info = Bundle.main.infoDictionary ?? [:]
        let version = info["CFBundleShortVersionString"] as? String ?? "?"
        let build = info["CFBundleVersion"] as? String ?? "?"
        let commit = info["WhereGitCommit"] as? String ?? "unknown"
        return "\(version) (\(build)) · \(commit)"
    }

    @Environment(\.openURL) private var openURL

    private var buildDescriptionText: some View {
        Text(Self.buildDescription)
            .font(.caption2.monospaced())
            .foregroundStyle(.secondary)
            .textSelection(.enabled)
    }

    private var privacyPolicyLink: some View {
        Button(MR.strings().privacy_policy.localized()) {
            if let url = URL(string: LinksKt.PRIVACY_POLICY_URL) {
                openURL(url)
            }
        }
        .font(.caption2)
        .buttonStyle(.borderless)
        .frame(minHeight: 44)
    }

    /// The licenses live in Where's page in Settings.app (Settings.bundle); this opens it.
    /// Settings.bundle pages don't exist for iOS apps running on a Mac ("Designed for iPad"), so
    /// this only works because the app isn't offered on Mac. If that changes, show the licenses
    /// in-app there (e.g. when `ProcessInfo.processInfo.isiOSAppOnMac`).
    private var licensesLink: some View {
        Button(MR.strings().open_source_licenses.localized()) {
            if let url = URL(string: UIApplication.openSettingsURLString) {
                openURL(url)
            }
        }
        .font(.caption2)
        .buttonStyle(.borderless)
        .frame(minHeight: 44) // a usable tap target, even though it reads as a small text link
    }

    @State private var friendToRemove: Shared.FriendEntry? = nil
    @State private var friendToRename: Shared.FriendEntry? = nil
    @State private var newFriendName: String = ""
    @State private var debugExpandedFriendId: String? = nil
    @State private var showDiagnosticLog = false
    /// Ticks each minute so any active "Sharing for Xh Ym" label re-renders live.
    @State private var nowTick: Int = 0

    var body: some View {
        NavigationStack {
            List {
                Section {
                    VStack(spacing: 12) {
                        HStack(spacing: 12) {
                            Button {
                                onCreateInvite()
                            } label: {
                                Label(MR.strings().invite.localized(), systemImage: "qrcode")
                                    .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.bordered)

                            Button {
                                onScanQr()
                            } label: {
                                Label(MR.strings().scan.localized(), systemImage: "qrcode.viewfinder")
                                    .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.bordered)
                        }


                    }
                }

                if !friends.isEmpty {
                    Section(MR.strings().friends.localized() + " (\(friends.count))") {
                        ForEach(friends, id: \.id) { friend in
                            VStack(alignment: .leading, spacing: 0) {
                                HStack {
                                    FriendInfoColumn(
                                        friend: friend,
                                        expiresAt: friendExpiresAt[friend.id],
                                        nowTick: nowTick,
                                    )
                                    Spacer()

                                    let isPaused = pausedFriendIds.contains(friend.id)
                                    Button {
                                        onTogglePause(friend.id)
                                    } label: {
                                        Image(systemName: isPaused ? "play.circle" : "pause.circle")
                                            .font(.title3)
                                            .foregroundStyle(isPaused ? .blue : .gray)
                                    }
                                    .buttonStyle(.plain)

                                    FriendOverflowMenu(
                                        friend: friend,
                                        isPaused: isPaused,
                                        hasTimer: friendExpiresAt[friend.id] != nil,
                                        onRename: {
                                            friendToRename = friend
                                            newFriendName = friend.name
                                        },
                                        onRemove: { friendToRemove = friend },
                                        onShareFor: { durationSec in
                                            if let d = durationSec {
                                                onSetFriendExpiry(friend.id, Int64(Date().timeIntervalSince1970) + d)
                                            } else {
                                                onSetFriendExpiry(friend.id, nil)
                                            }
                                        },
                                    )
                                }
                                if debugExpandedFriendId == friend.id {
                                    FriendDebugView(friend: friend)
                                }
                            }
                            .contentShape(Rectangle())
                            .onTapGesture { onZoomTo(friend.id) }
                            .onLongPressGesture {
                                debugExpandedFriendId = debugExpandedFriendId == friend.id ? nil : friend.id
                            }
                            .swipeActions {
                                Button(MR.strings().remove.localized(), role: .destructive) {
                                    friendToRemove = friend
                                }
                            }
                        }
                    }
                } else {
                    Section {
                        Text(MR.strings().no_friends_yet.localized())
                            .foregroundStyle(.secondary)
                            .font(.subheadline)
                    }
                }
                if !diagnosticLog.isEmpty && debugExpandedFriendId != nil {
                    let hasError = diagnosticLog.contains { $0.contains("FAIL") || $0.contains("DESYNC") || $0.contains("STORAGE") }
                    Section {
                        Button {
                            showDiagnosticLog.toggle()
                        } label: {
                            Label(
                                showDiagnosticLog ? "Hide Events" : "Events (\(diagnosticLog.count))",
                                systemImage: showDiagnosticLog ? "chevron.down" : "chevron.right"
                            )
                            .font(.caption2)
                            .fontDesign(.monospaced)
                            .foregroundStyle(hasError ? .red : .secondary)
                        }
                        .buttonStyle(.plain)
                        if showDiagnosticLog {
                            ForEach(diagnosticLog, id: \.self) { event in
                                let isError = event.contains("FAIL") || event.contains("DESYNC") || event.contains("STORAGE")
                                Text(event)
                                    .font(.caption2)
                                    .fontDesign(.monospaced)
                                    .foregroundStyle(isError ? .red : .secondary)
                            }
                        }
                    }
                }
                // A row styled like a footer (clear background), so there's no empty section block.
                Section {
                    ViewThatFits(in: .horizontal) {
                        HStack(alignment: .firstTextBaseline) {
                            buildDescriptionText
                            Spacer(minLength: 8)
                            privacyPolicyLink
                            licensesLink
                        }
                        VStack(alignment: .leading, spacing: 4) {
                            buildDescriptionText
                            HStack(alignment: .firstTextBaseline, spacing: 16) {
                                privacyPolicyLink
                                licensesLink
                            }
                        }
                        VStack(alignment: .leading, spacing: 4) {
                            buildDescriptionText
                            privacyPolicyLink
                            licensesLink
                        }
                    }
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets(top: 4, leading: 20, bottom: 4, trailing: 20))
                }
            }
            .navigationTitle(MR.strings().friends.localized())
            .navigationBarTitleDisplayMode(.inline)
            .task {
                while !Task.isCancelled {
                    try? await Task.sleep(for: .seconds(60))
                    nowTick &+= 1
                }
            }
            .confirmationDialog(
                (MR.strings().remove_friend_title.localized()) + " (\(friendToRemove?.name ?? MR.strings().friend_.localized()))?",
                isPresented: Binding(get: { friendToRemove != nil }, set: { if !$0 { friendToRemove = nil } }),
                titleVisibility: .visible
            ) {
                Button(MR.strings().remove.localized(), role: .destructive) {
                    if let friend = friendToRemove {
                        onRemove(friend.id)
                    }
                }
            } message: {
                Text(MR.strings().permanently_delete_key_warning.localized())
            }
            .alert(MR.strings().rename_friend_title.localized(), isPresented: Binding(get: { friendToRename != nil }, set: { if !$0 { friendToRename = nil } })) {
                TextField(MR.strings().friend_name_label.localized(), text: $newFriendName)
                Button(MR.strings().rename.localized()) {
                    if let friend = friendToRename {
                        onRename(friend.id, newFriendName)
                    }
                }
                Button(MR.strings().cancel.localized(), role: .cancel) {
                    friendToRename = nil
                }
            }
        }
    }
}

private struct FriendInfoColumn: View {
    let friend: Shared.FriendEntry
    let expiresAt: Int64?
    let nowTick: Int

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            let pendingText = "(" + MR.strings().pending.localized() + ")"
            let displayName: String = friend.isConfirmed || friend.inviteUnanswered ? friend.name : friend.name + " " + pendingText
            Text(displayName).font(.body)
            Text(friend.safetyNumber)
                .font(.caption2)
                .fontDesign(.monospaced)
                .foregroundStyle(.secondary)
            let display = friend.displayState(
                nowSeconds: Int64(Date().timeIntervalSince1970),
                lastPingSeconds: friend.lastSeenSeconds,
                dimWindowSeconds: PeerDisplayKt.STOPPED_PIN_DIM_WINDOW_SECONDS,
            )
            if !friend.inviteUnanswered {
                Text(friend.isConfirmed ? peerSubtitleText(display) : MR.strings().invite_waiting.localized())
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            if friend.inviteUnanswered {
                Text(MR.strings().invite_unanswered.localized())
                    .font(.caption)
                    .foregroundStyle(.red)
            } else if friend.mayNeedRepair {
                Text(MR.strings().friend_may_need_repair_warning.localized())
                    .font(.caption)
                    .foregroundStyle(.red)
            } else if friend.isStale {
                Text(MR.strings().friend_inactive_warning.localized())
                    .font(.caption)
                    .foregroundStyle(.red)
            }
            if let exp = expiresAt {
                // nowTick is a property input; SwiftUI re-evaluates this body whenever
                // the parent sheet bumps the ticker, so the remaining-time label stays current.
                let nowSec = Int64(Date().timeIntervalSince1970)
                let rem = max(0, exp - nowSec)
                let h = rem / 3600
                let m = (rem % 3600) / 60
                let left = h > 0 ? "\(h)h \(m)m" : "\(m)m"
                Text(MR.strings().sharing_for_remaining.localized(args: [left as NSString]))
                    .font(.caption)
                    .foregroundStyle(.blue)
            }
        }
    }
}

private struct FriendOverflowMenu: View {
    let friend: Shared.FriendEntry
    let isPaused: Bool
    let hasTimer: Bool
    let onRename: () -> Void
    let onRemove: () -> Void
    let onShareFor: (Int64?) -> Void

    var body: some View {
        Menu {
            if !isPaused {
                Section(MR.strings().stop_sharing_after.localized()) {
                    Button(MR.strings().share_for_30m.localized()) { onShareFor(30 * 60) }
                    Button(MR.strings().share_for_1h.localized())  { onShareFor(60 * 60) }
                    Button(MR.strings().share_for_4h.localized())  { onShareFor(4 * 60 * 60) }
                    Button(MR.strings().share_for_8h.localized())  { onShareFor(8 * 60 * 60) }
                    if hasTimer {
                        Button(MR.strings().share_indefinitely.localized()) { onShareFor(nil) }
                    }
                }
            }
            Button(MR.strings().rename.localized(), systemImage: "pencil") { onRename() }
            Button(MR.strings().remove.localized(), systemImage: "trash", role: .destructive) { onRemove() }
        } label: {
            Image(systemName: "ellipsis.circle")
                .font(.title3)
                .foregroundStyle(.gray)
        }
        .buttonStyle(.plain)
    }
}

private struct FriendDebugView: View {
    let friend: Shared.FriendEntry

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            let recvTs = friend.lastRecvTs
            let sentTs = friend.lastSentTs
            let recvToken = friend.session.recvToken.toHex().prefix(8)
            let sendToken = friend.session.sendToken.toHex().prefix(8)
            Text("recv: \(timeAgoStringFromSeconds(recvTs))  sent: \(timeAgoStringFromSeconds(sentTs))  poll: \(timeAgoStringFromSeconds(friend.lastPollTs))")
            Text("recvTok: \(recvToken)  sendTok: \(sendToken)")
            Text("caughtUp: \(friend.isCaughtUp ? "YES" : "no")")
        }
        .font(.caption2)
        .fontDesign(.monospaced)
        .foregroundStyle(.secondary)
        .padding(.vertical, 2)
    }
}
