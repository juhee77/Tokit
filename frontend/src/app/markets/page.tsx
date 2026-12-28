import { connection } from 'next/server'
import { MarketsBoard } from '@/components/sto/markets-board'
import { fetchPublicApi, type AssetResponse } from '@/lib/server-api'

export default async function MarketsPage() {
  // 빌드 시점이 아니라 요청할 때마다 조회한다.
  await connection()

  let assets: AssetResponse[]
  try {
    assets = await fetchPublicApi<AssetResponse[]>('/api/assets')
  } catch (error) {
    console.error('Failed to load assets', error)
    return (
      <div className="p-20 text-center text-muted-foreground">
        자산 목록을 불러오지 못했습니다. 잠시 후 새로고침해 주세요.
      </div>
    )
  }

  return <MarketsBoard assets={assets} />
}
