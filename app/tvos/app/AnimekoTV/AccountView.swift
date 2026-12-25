/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import AnimekoKit
import CoreImage.CIFilterBuiltins
import SwiftUI

@MainActor
@Observable
final class AccountModel {
    /// 没有登录时为 nil
    private(set) var user: TvUser?
    /// 在这台电视上添加过的账号
    private(set) var accounts: [TvSavedAccount] = []

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var account: TvAccount?

    init(application: TvApplication) {
        self.application = application
    }

    func start() {
        guard account == nil else { return }
        account = TvAccount(application: application) { [weak self] user in
            MainActor.assumeIsolated {
                self?.user = user
                self?.reloadAccounts()
            }
        }
    }

    func reloadAccounts() { accounts = application.accounts }
}

/// 这台电视上的账号. 选择其他账号会切换过去.
struct AccountView: View {
    let application: TvApplication
    let app: AppModel
    let model: AccountModel

    @State private var isLoginPresented = false
    @State private var isSettingsPresented = false
    @State private var isRemovePresented = false

    private var current: TvSavedAccount? {
        model.accounts.first { $0.id == application.accountId }
    }

    var body: some View {
        VStack(spacing: 60) {
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: 60) {
                    ForEach(model.accounts, id: \.id) { account in
                        AccountButton(
                            name: account.name.isEmpty ? "游客" : account.name,
                            isCurrent: account.id == application.accountId
                        ) {
                            app.switchAccount(to: account.id)
                        } image: {
                            if let url = account.avatarUrl {
                                RemoteImage(url: url)
                            } else {
                                Image(systemName: "person.fill").font(.system(size: 80))
                            }
                        }
                    }
                    if model.user != nil {
                        AccountButton(name: "添加账号", isCurrent: false) {
                            isLoginPresented = true
                        } image: {
                            Image(systemName: "plus").font(.system(size: 80))
                        }
                    }
                }
                .padding(40)
                .frame(minWidth: 1700)
            }
            .scrollClipDisabled()
            .focusSection()

            Text(message).foregroundStyle(.secondary)

            HStack(spacing: 40) {
                if model.user == nil {
                    Button(current?.userId == nil ? "扫码登录" : "重新登录") { isLoginPresented = true }
                }
                if current?.userId != nil || model.accounts.count > 1 {
                    Button("移除当前账号", role: .destructive) { isRemovePresented = true }
                }
            }
            .focusSection()

            Divider().frame(width: 800)

            VStack(spacing: 16) {
                Button { isSettingsPresented = true } label: { Label("设置", systemImage: "gearshape") }
                Text("由这台电视上的所有账号共用").font(.caption).foregroundStyle(.secondary)
            }
            .focusSection()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onAppear { model.reloadAccounts() }
        .fullScreenCover(isPresented: $isSettingsPresented) { SettingsView(application: application) }
        .fullScreenCover(isPresented: $isLoginPresented, onDismiss: model.reloadAccounts) {
            QrLoginView(application: application) { accountID in
                app.switchAccount(to: accountID)
            }
        }
        .confirmationDialog("移除当前账号？", isPresented: $isRemovePresented, titleVisibility: .visible) {
            Button("移除", role: .destructive) { app.removeCurrentAccount() }
        } message: {
            Text("会删除此账号保存在这台电视上的登录状态和观看记录。已同步到服务器的数据不受影响。")
        }
    }

    private var message: String {
        if model.user != nil { return "收藏和观看进度会自动同步" }
        return current?.userId == nil ? "登录后可以与其他设备同步收藏和观看进度" : "登录已过期"
    }
}

private struct AccountButton<Content: View>: View {
    let name: String
    let isCurrent: Bool
    let action: () -> Void
    @ViewBuilder let image: Content

    var body: some View {
        VStack(spacing: 24) {
            Button(action: action) {
                image
                    .frame(width: 200, height: 200)
                    .background(.quaternary)
                    .clipShape(.circle)
            }
            .buttonStyle(.plain)
            .buttonBorderShape(.circle)
            .accessibilityLabel(name)
            Label {
                Text(name).lineLimit(1)
            } icon: {
                if isCurrent { Image(systemName: "checkmark.circle.fill") }
            }
            .font(.callout)
            .foregroundStyle(isCurrent ? .primary : .secondary)
        }
        .frame(width: 260)
    }
}

@MainActor
@Observable
private final class QrLoginModel {
    private(set) var state: TvQrLoginState?
    private(set) var qrImage: UIImage?

    @ObservationIgnored
    private var login: TvQrLogin?
    @ObservationIgnored
    private var qrContent: String?

    func start(application: TvApplication) {
        login?.close()
        login = TvQrLogin(application: application, deviceName: UIDevice.current.name) { [weak self] state in
            MainActor.assumeIsolated { self?.update(state) }
        }
    }

    func close() {
        login?.close()
        login = nil
    }

    private func update(_ state: TvQrLoginState) {
        self.state = state
        // 等待期间每秒都会更新, 内容不变时不需要重新生成图片
        guard qrContent != state.qrContent else { return }
        qrContent = state.qrContent
        qrImage = state.qrContent.flatMap(Self.makeQrImage)
    }

    private static func makeQrImage(_ content: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(content.utf8)
        guard let output = filter.outputImage,
              let image = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: image)
    }
}

struct QrLoginView: View {
    let application: TvApplication
    /// 参数为登录成功的账号的 ID, 可能不是当前账号
    let onLogin: (String) -> Void

    @State private var model = QrLoginModel()
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 40) {
            Text("扫码登录").font(.title2).bold()
            ZStack {
                RoundedRectangle(cornerRadius: 24).fill(.white)
                if let image = model.qrImage {
                    Image(uiImage: image)
                        .interpolation(.none)
                        .resizable()
                        .padding(32)
                        .opacity(model.state?.status == .scanned ? 0.2 : 1)
                        .accessibilityLabel("登录二维码")
                } else if model.state?.status == .loading {
                    ProgressView().tint(.black)
                }
            }
            .frame(width: 480, height: 480)
            Text(message).multilineTextAlignment(.center)
            HStack(spacing: 40) {
                if model.state?.status == .failed || model.state?.status == .rejected {
                    Button("重新获取二维码") { model.start(application: application) }
                }
                Button("取消") { dismiss() }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(.regularMaterial)
        .onAppear { model.start(application: application) }
        .onDisappear { model.close() }
        .onChange(of: model.state?.status) { _, status in
            guard status == .approved, let accountID = model.state?.accountId else { return }
            dismiss()
            onLogin(accountID)
        }
    }

    private var message: String {
        switch model.state?.status {
        case .waiting: "用手机上已登录的 Animeko 扫描二维码"
        case .scanned:
            if let nickname = model.state?.nickname { "\(nickname)，请在手机上确认登录" } else { "请在手机上确认登录" }
        case .approved: "登录成功"
        case .rejected: "已在手机上取消登录"
        case .failed: "获取二维码失败，请检查网络"
        default: "正在获取二维码"
        }
    }
}
