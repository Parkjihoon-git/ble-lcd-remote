import UIKit
import CoreBluetooth

/// 근처 BLE 장치 목록 (검색되는 대로 추가됨)
final class ScanViewController: UITableViewController, UIAdaptivePresentationControllerDelegate {

    var onSelect: ((CBPeripheral, String?) -> Void)?
    var onCancel: (() -> Void)?
    var onRescan: (() -> Void)?
    var savedId: UUID?

    private struct Item {
        let peripheral: CBPeripheral   // 연결하려면 장치 객체를 붙잡고 있어야 함
        var name: String?
        var rssi: Int
        let connected: Bool
    }
    private var items: [Item] = []
    /// 화면에 보여주는 장치: 이름이 YMB 또는 JDY 로 시작하는 것만 (주변 장치가 너무 많아서)
    private var shown: [Item] { items.filter { Self.isOurDevice($0.name) } }
    private var finished = false

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "YMB·JDY 장치 찾는 중…"
        navigationItem.leftBarButtonItem = UIBarButtonItem(barButtonSystemItem: .cancel,
                                                           target: self,
                                                           action: #selector(cancelTapped))
        navigationItem.rightBarButtonItem = UIBarButtonItem(title: "다시 찾기", style: .plain,
                                                            target: self,
                                                            action: #selector(rescanTapped))
        navigationController?.presentationController?.delegate = self
    }

    /// 목록 비우고 다시 검색 시작할 때
    func reset() {
        items.removeAll()
        finished = false
        if isViewLoaded {
            title = "YMB·JDY 장치 찾는 중…"
            tableView.reloadData()
        }
    }

    func update(_ peripheral: CBPeripheral, name: String?, rssi: Int, connected: Bool = false) {
        if let i = items.firstIndex(where: { $0.peripheral.identifier == peripheral.identifier }) {
            if let n = name, !n.isEmpty { items[i].name = n }   // 이름은 나중에 오는 경우가 많음
            if !connected { items[i].rssi = rssi }
        } else {
            let n = (name?.isEmpty == false) ? name : nil
            items.append(Item(peripheral: peripheral, name: n, rssi: rssi, connected: connected))
        }
        sortItems()
        if isViewLoaded {
            title = shown.isEmpty ? (finished ? "YMB·JDY 장치를 찾지 못했어요" : "YMB·JDY 장치 찾는 중…") : (finished ? "장치 선택" : "장치 선택 (찾는 중…)")
            tableView.reloadData()
        }
    }

    /// 우리 장치 이름 앞부분 — 목록 맨 위에 ★로 표시 (대소문자 무시)
    static let ourPrefixes = ["YMB", "JDY"]
    static func isOurDevice(_ name: String?) -> Bool {
        guard let n = name?.trimmingCharacters(in: .whitespaces).uppercased() else { return false }
        return ourPrefixes.contains { n.hasPrefix($0.uppercased()) }
    }

    /// 이미 연결됨 → 저장된 장치 → YMB- 장치 → 이름 있는 장치(신호 센 순) → 이름 없는 장치
    private func sortItems() {
        let saved = savedId
        items.sort { a, b in
            if a.connected != b.connected { return a.connected }
            let aSaved = a.peripheral.identifier == saved, bSaved = b.peripheral.identifier == saved
            if aSaved != bSaved { return aSaved }
            let aOur = Self.isOurDevice(a.name), bOur = Self.isOurDevice(b.name)
            if aOur != bOur { return aOur }
            if (a.name != nil) != (b.name != nil) { return a.name != nil }
            return a.rssi > b.rssi
        }
    }

    func scanFinished() {
        finished = true
        if isViewLoaded { title = shown.isEmpty ? "YMB·JDY 장치를 찾지 못했어요" : "장치 선택" }
    }

    @objc private func cancelTapped() {
        dismiss(animated: true)
        onCancel?()
    }

    @objc private func rescanTapped() {
        onRescan?()
    }

    // 아래로 쓸어내려 닫은 경우
    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        onCancel?()
    }

    // MARK: - 표

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        shown.count
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "cell")
            ?? UITableViewCell(style: .subtitle, reuseIdentifier: "cell")
        let item = shown[indexPath.row]
        cell.textLabel?.text = item.name ?? "(이름 없음)"
        cell.textLabel?.textColor = item.name == nil ? .secondaryLabel : .label
        var detail: [String] = []
        if item.connected { detail.append("이미 연결됨") }
        else { detail.append("\(item.rssi) dBm") }
        if item.peripheral.identifier == savedId { detail.append("저장된 장치") }
        detail.append(String(item.peripheral.identifier.uuidString.prefix(8)))
        cell.detailTextLabel?.text = detail.joined(separator: " · ")
        cell.detailTextLabel?.textColor = .secondaryLabel
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        let item = shown[indexPath.row]
        dismiss(animated: true)
        onSelect?(item.peripheral, item.name)
    }
}
