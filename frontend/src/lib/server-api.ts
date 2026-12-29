// 서버 컴포넌트에서 공개 API를 호출한다. 로그인 토큰은 브라우저 localStorage에만 있으므로
// 인증이 필요한 API는 여기서 부를 수 없다.
const API_BASE_URL =
  process.env.API_INTERNAL_URL || process.env.NEXT_PUBLIC_API_URL || 'http://localhost:8080'

export interface AssetResponse {
  id: number
  symbol: string
  name: string
  contractAddress: string
  totalSupply: number
  status: string
  issuePrice: number
  currentAmount: number
  totalInvestors: number
}

export async function fetchPublicApi<T>(endpoint: string): Promise<T> {
  const response = await fetch(`${API_BASE_URL}${endpoint}`, {
    cache: 'no-store',
    signal: AbortSignal.timeout(5000),
  })
  if (!response.ok) {
    throw new Error(`${endpoint} 응답 오류: ${response.status}`)
  }
  return (await response.json()).data as T
}
