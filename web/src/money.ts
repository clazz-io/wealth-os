export function money(value: string) {
  const signed = BigInt(value);
  const magnitude = signed < 0n ? -signed : signed;
  return (signed < 0n ? "−¥" : "¥") + (magnitude / 100n).toLocaleString("zh-CN") +
    "." + String(magnitude % 100n).padStart(2,"0");
}
