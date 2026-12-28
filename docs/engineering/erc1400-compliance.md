# 온체인 컴플라이언스 우회 차단

> 백엔드에서 한 것과 같은 방식입니다. **주장을 테스트로 바꿉니다.**

이 프로젝트는 "KYC 인증을 마친 지갑만 토큰을 전송할 수 있다"를 규제 준수의 근거로 내세웁니다.
그런데 컨트랙트에 테스트가 한 줄도 없어, 그 주장이 성립하는지 아무도 확인한 적이 없었습니다.

## 발견: 컴플라이언스가 통째로 우회 가능했다

`AssetToken`은 `transferByPartition`에 화이트리스트 검사를 걸어두었지만,
**상속받은 `ERC20.transfer`는 아무 검사 없이 열려 있었습니다.** 누구든 표준 ERC20 전송으로
KYC 미인증 지갑에 토큰을 보낼 수 있었습니다.

더 나쁜 것은 그 경로가 파티션 원장을 갱신하지 않는다는 점이었습니다.
백엔드 대사(Reconciliation) 배치는 `balanceOfByPartition`을 신뢰하는데, ERC20 잔고만 움직이고
파티션 잔고는 그대로 남아 **두 원장이 어긋납니다.** 대사 결과 자체가 무의미해집니다.

| 검증 항목 | 수정 전 | 수정 후 |
| :--- | :---: | :---: |
| ERC20 `transfer`로 화이트리스트 우회 | **우회 성공** | 차단 |
| 파티션 잔고 ↔ ERC20 잔고 일치 | ERC20 10 / 파티션 **0** | 일치 |
| `issue()` 후 `partitionsOf` 조회 | **빈 배열** | DEFAULT 파티션 반환 |

## 해결: 모든 토큰 이동이 지나가는 단일 지점에 검사를 건다

OpenZeppelin v5의 `_update` 훅을 오버라이드했습니다. `transfer`·`transferFrom`·
`transferByPartition` 등 **어떤 경로로 들어오든 반드시 통과하는 지점**이라,
함수를 하나씩 막는 방식과 달리 누락이 생기지 않습니다.

```solidity
function _update(address from, address to, uint256 value) internal virtual override {
    if (from != address(0) && to != address(0)) {   // 발행·상환은 owner 권한으로 이미 통제됨
        require(_whitelist[from], "Compliance Check Failed");
        require(_whitelist[to],   "Compliance Check Failed");

        if (!_partitionTransferInProgress) {        // 파티션 경로가 이미 옮겼으면 중복 반영 금지
            _partitionBalances[DEFAULT_PARTITION][from] -= value;
            _partitionBalances[DEFAULT_PARTITION][to]   += value;
            _registerPartition(to, DEFAULT_PARTITION);
        }
    }
    super._update(from, to, value);
}
```

동시에 표준 ERC20 경로로 토큰이 움직여도 파티션 원장이 함께 갱신되게 해,
두 원장이 어긋나지 않도록 했습니다.

이 수정은 **새로운 위험을 만듭니다.** `transferByPartition`은 파티션 잔고를 직접 옮긴 뒤
`_transfer`를 호출하므로, `_update`가 같은 이전을 또 반영하면 **두 배로 차감**됩니다.
`_partitionTransferInProgress` 플래그로 막고, 그 플래그가 실제로 동작하는지를
별도 테스트 3건(단건 차감·원장 일치·연속 전송 총량 보존)으로 검증합니다.

```bash
cd blockchain && npx hardhat test
```

