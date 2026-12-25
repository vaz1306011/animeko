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
            MainActor.assumeIsolated { self?.user = user }
        }
    }

    func logout() { account?.logout() }
}

struct AccountView: View {
    let application: TvApplication
    let model: AccountModel

    @State private var isLoginPresented = false
    @State private var isLogoutPresented = false

    var body: some View {
        VStack(spacing: 40) {
            if let user = model.user {
                RemoteImage(url: user.avatarUrl ?? "")
                    .frame(width: 200, height: 200)
                    .clipShape(.circle)
                Text(user.name).font(.title2)
                Text("收藏和观看进度会自动同步").foregroundStyle(.secondary)
                Button("退出登录", role: .destructive) { isLogoutPresented = true }
            } else {
                Image(systemName: "person.crop.circle").font(.system(size: 160)).foregroundStyle(.secondary)
                Text("登录后可以与其他设备同步收藏和观看进度").foregroundStyle(.secondary)
                Button("扫码登录") { isLoginPresented = true }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .fullScreenCover(isPresented: $isLoginPresented) {
            QrLoginView(application: application)
        }
        .confirmationDialog("退出登录？", isPresented: $isLogoutPresented, titleVisibility: .visible) {
            Button("退出登录", role: .destructive) { model.logout() }
        } message: {
            Text("本机的观看记录会保留")
        }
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
            if status == .approved { dismiss() }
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
