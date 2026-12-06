import CoreBluetooth
import CryptoKit
import Foundation

/// Bluetooth LE 初回ペアリング(docs/PROTOCOL.md 2章)。iPhone はセントラル側。
/// 見つけただけでは登録しない。両端末に同じ 6 桁が出て、利用者が「一致」を押した時だけ登録する。
@MainActor
final class BlePairing: NSObject, ObservableObject {
    enum Phase: Equatable {
        case idle, scanning, connecting, confirm(code: String, peerName: String), registering, waitingPeer, done, error(String)
    }

    @Published private(set) var phase: Phase = .idle

    static let service = CBUUID(string: "6b3f0001-8f2a-4c1e-9a77-2f0c5e1a0001")
    static let chClientHello = CBUUID(string: "6b3f0002-8f2a-4c1e-9a77-2f0c5e1a0001")
    static let chAdminHello = CBUUID(string: "6b3f0003-8f2a-4c1e-9a77-2f0c5e1a0001")

    private let store: Store
    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private let eph = P256.KeyAgreement.PrivateKey()
    private let nonce = P2PCrypto.random(16)
    private var clientHello: [String: Any]?
    private var serverUrl = ""

    init(store: Store) {
        self.store = store
        super.init()
    }

    func start(serverUrl: String) {
        self.serverUrl = serverUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        phase = .scanning
        central = CBCentralManager(delegate: self, queue: .main)
    }

    func cancel() {
        central?.stopScan()
        if let p = peripheral { central?.cancelPeripheralConnection(p) }
        phase = .idle
    }

    private var adminHello: Data {
        let o: [String: Any] = [
            "v": 1, "role": "admin", "name": store.myName, "server": serverUrl,
            "signPub": Identity.signPub, "ephPub": P2PCrypto.b64u(eph.publicKey.x963Representation),
            "nonce": P2PCrypto.b64u(nonce),
        ]
        return try! JSONSerialization.data(withJSONObject: o)
    }

    private func transcript(_ c: [String: Any]) -> Data? {
        guard let cs = (c["signPub"] as? String).flatMap(P2PCrypto.unb64u),
              let ce = (c["ephPub"] as? String).flatMap(P2PCrypto.unb64u),
              let cn = (c["nonce"] as? String).flatMap(P2PCrypto.unb64u) else { return nil }
        return P2PCrypto.transcript(aSign: Identity.signPubRaw, aEph: eph.publicKey.x963Representation, aNonce: nonce,
                                    cSign: cs, cEph: ce, cNonce: cn)
    }

    /// 利用者が「一致」を押した
    func confirm() {
        guard let c = clientHello, let t = transcript(c), let peerPub = c["signPub"] as? String,
              let ephRaw = (c["ephPub"] as? String).flatMap(P2PCrypto.unb64u),
              let peerEph = try? P256.KeyAgreement.PublicKey(x963Representation: ephRaw),
              let secret = try? eph.sharedSecretFromKeyAgreement(with: peerEph) else {
            phase = .error("相手の情報が正しくありません")
            return
        }
        if let p = peripheral { central.cancelPeripheralConnection(p) }
        let key = P2PCrypto.sharedKey(ecdh: secret, t: t)
        let pairId = P2PCrypto.pairId(t)
        phase = .registering
        Task {
            do {
                // 相手が先に登録するとは限らないので、相手の登録が済むまで最大 2 分くり返し確認する
                var peerDone = try await register(pairId: pairId, peerPub: peerPub)
                store.savePairing(Pairing(pairId: pairId, serverUrl: serverUrl, peerName: c["name"] as? String ?? "", peerSignPub: peerPub), key: key)
                store.serverUrl = serverUrl
                phase = .waitingPeer
                for _ in 0..<60 where !peerDone {
                    try await Task.sleep(nanoseconds: 2_000_000_000)
                    peerDone = try await register(pairId: pairId, peerPub: peerPub)
                }
                phase = peerDone ? .done : .error("Android 側の登録が確認できません。Android で「同じ」を押したか確認してください")
            } catch {
                phase = .error("登録に失敗しました: \(error.localizedDescription)")
            }
        }
    }

    func reject() {
        if let p = peripheral { central.cancelPeripheralConnection(p) }
        phase = .error("番号が一致しないため中止しました")
    }

    private func register(pairId: String, peerPub: String) async throws -> Bool {
        guard let url = URL(string: "\(serverUrl)/api/register") else { throw URLError(.badURL) }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let body: [String: Any] = [
            "pairId": pairId, "role": "admin", "signPub": Identity.signPub, "peerSignPub": peerPub,
            "sig": Identity.sign("p2pcall-register:\(pairId):admin:\(peerPub)"),
        ]
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, res) = try await URLSession.shared.data(for: req)
        guard (res as? HTTPURLResponse)?.statusCode == 200 else {
            throw NSError(domain: "p2pcall", code: (res as? HTTPURLResponse)?.statusCode ?? 0,
                          userInfo: [NSLocalizedDescriptionKey: "サーバー応答 \((res as? HTTPURLResponse)?.statusCode ?? 0)"])
        }
        return (try JSONSerialization.jsonObject(with: data) as? [String: Any])?["peerRegistered"] as? Bool ?? false
    }
}

extension BlePairing: CBCentralManagerDelegate, CBPeripheralDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        MainActor.assumeIsolated {
            switch central.state {
            case .poweredOn: central.scanForPeripherals(withServices: [Self.service])
            case .unauthorized: phase = .error("設定アプリで Bluetooth の使用を許可してください")
            case .poweredOff: phase = .error("Bluetooth をオンにしてください")
            default: break
            }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                                    advertisementData: [String: Any], rssi RSSI: NSNumber) {
        MainActor.assumeIsolated {
            // 近距離のみ(電波強度で制限)
            guard RSSI.intValue > -75, self.peripheral == nil else { return }
            central.stopScan()
            self.peripheral = peripheral
            peripheral.delegate = self
            phase = .connecting
            central.connect(peripheral)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        MainActor.assumeIsolated { peripheral.discoverServices([Self.service]) }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        MainActor.assumeIsolated { phase = .error("接続できませんでした。もう一度やり直してください") }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        MainActor.assumeIsolated {
            guard let s = peripheral.services?.first(where: { $0.uuid == Self.service }) else {
                phase = .error("相手のアプリが見つかりません")
                return
            }
            peripheral.discoverCharacteristics([Self.chClientHello, Self.chAdminHello], for: s)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        MainActor.assumeIsolated {
            guard let c = service.characteristics?.first(where: { $0.uuid == Self.chClientHello }) else { return }
            peripheral.readValue(for: c)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            guard characteristic.uuid == Self.chClientHello, let v = characteristic.value,
                  let o = try? JSONSerialization.jsonObject(with: v) as? [String: Any], o["role"] as? String == "client",
                  let t = transcript(o) else {
                phase = .error("相手の情報を読み取れませんでした")
                return
            }
            clientHello = o
            // 自分の Hello を送ると、Android 側にも同じ番号が出る
            if let w = characteristic.service?.characteristics?.first(where: { $0.uuid == Self.chAdminHello }) {
                peripheral.writeValue(adminHello, for: w, type: .withResponse)
            }
            phase = .confirm(code: P2PCrypto.sas(t), peerName: o["name"] as? String ?? "")
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            if error != nil { phase = .error("相手に情報を送れませんでした") }
        }
    }
}
