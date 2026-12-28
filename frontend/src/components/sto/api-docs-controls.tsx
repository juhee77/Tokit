"use client"

import { useState } from "react"
import { Check, Copy, Terminal } from "lucide-react"

/** API 문서에서 브라우저가 필요한 부분(복사, 예제 언어 전환)만 담는다. */
export function CopyButton({ text, className, size = "w-4 h-4" }: { text: string; className?: string; size?: string }) {
  const [copied, setCopied] = useState(false)

  const copy = async () => {
    await navigator.clipboard.writeText(text)
    setCopied(true)
    setTimeout(() => setCopied(false), 1500)
  }

  return (
    <button onClick={copy} aria-label="복사" className={className}>
      {copied ? <Check className={`${size} text-green-400`} /> : <Copy className={size} />}
    </button>
  )
}

export function CodeSample({ curl, javascript }: { curl: string; javascript: string }) {
  const [codeType, setCodeType] = useState<"curl" | "javascript">("curl")
  const code = codeType === "curl" ? curl : javascript
  const tabClass = (type: "curl" | "javascript") =>
    `px-2 py-0.5 rounded ${codeType === type ? "bg-secondary text-secondary-foreground" : "text-muted-foreground"}`

  return (
    <div className="space-y-2">
      <div className="flex justify-between items-center border-b border-outline-variant/40 pb-2">
        <p className="text-[10px] uppercase font-bold text-muted-foreground tracking-wider flex items-center gap-1">
          <Terminal className="w-3.5 h-3.5" /> Sample Request
        </p>
        <div className="flex gap-2 text-[10px] font-semibold">
          <button onClick={() => setCodeType("curl")} className={tabClass("curl")}>cURL</button>
          <button onClick={() => setCodeType("javascript")} className={tabClass("javascript")}>Javascript</button>
        </div>
      </div>

      <div className="relative">
        <pre className="bg-surface-container border border-outline-variant rounded p-3 font-mono text-[10px] text-foreground overflow-x-auto min-h-36 max-h-96">
          {code}
        </pre>
        <CopyButton
          text={code}
          size="w-3 h-3"
          className="absolute right-2 top-2 bg-surface hover:bg-surface/80 border border-outline-variant text-muted-foreground hover:text-foreground p-1.5 rounded transition-all"
        />
      </div>
    </div>
  )
}
