"""prometheus.txt 의 tokit_matching_phase 타이머를 구간별 표로 집계한다."""
import re
import sys

text = open(sys.argv[1]).read()
sums, counts, maxes, q = {}, {}, {}, {}
for line in text.splitlines():
    m = re.match(r'tokit_matching_phase_seconds_(sum|count|max)\{[^}]*phase="(\w+)"[^}]*\} (\S+)', line)
    if m:
        kind, phase, v = m.group(1), m.group(2), float(m.group(3))
        {'sum': sums, 'count': counts, 'max': maxes}[kind][phase] = v
        continue
    m = re.match(r'tokit_matching_phase_seconds\{[^}]*phase="(\w+)"[^}]*quantile="([\d.]+)"[^}]*\} (\S+)', line)
    if m:
        q.setdefault(m.group(1), {})[m.group(2)] = float(m.group(3))

matchings = counts.get('TOTAL', 0)
held = sums['TOTAL'] - sums['ASSET_LOCK']
print(f"매칭 {int(matchings)}건, 체결(정산) {int(counts.get('SETTLEMENT', 0))}건")
print(f"매칭 1건 평균: 전체 {sums['TOTAL'] / matchings * 1000:.2f} ms, "
      f"종목 락 대기 {sums['ASSET_LOCK'] / matchings * 1000:.2f} ms, "
      f"락 보유 {held / matchings * 1000:.2f} ms")
print(f"락 보유 구간 기준 이론 상한: {matchings / held:.1f} 건/s\n")

order = ['ORDER_RELOAD', 'CANDIDATE_QUERY', 'MATCH_ENGINE', 'SETTLEMENT', 'ORDER_BOOK_DELTA',
         'ORDER_SAVE', 'FLUSH', 'COMMIT']
sub = ['SETTLE_ENTITY_LOAD', 'SETTLE_KRW_WALLET_LOCK', 'SETTLE_ASSET_WALLET_LOCK',
       'SETTLE_TRADE_INSERT', 'SETTLE_FEE_LEDGER']
# 백분위는 시간 창이 지나면 감쇠하므로(소진이 끝난 뒤 수집하면 0이 된다) 합계와 횟수만 쓴다.
print(f"{'구간':<26}{'호출':>8}{'매칭당 ms':>11}{'보유 대비':>10}")
covered = 0.0
for p in order + ['--'] + sub:
    if p == '--':
        print(f"  {'(정산 세부)':<24}")
        continue
    s = sums.get(p, 0.0)
    if p in order:
        covered += s
    print(f"{('  ' if p in sub else '') + p:<26}{int(counts.get(p, 0)):>8}{s / matchings * 1000:>11.3f}"
          f"{s / held * 100:>9.1f}%")
settle_sub = sum(sums.get(p, 0) for p in sub)
print(f"\n계측 구간 합 / 락 보유 = {covered / held * 100:.1f}% (나머지는 계측 사이의 틈)")
print(f"정산 세부 합 / 정산 = {settle_sub / sums['SETTLEMENT'] * 100:.1f}%")
