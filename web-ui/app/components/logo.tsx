import type { ComponentPropsWithRef } from "react";

// 应用图标（千问大小姐）：直接用应用 logo 作为网页里的 Logo
export default function Logo(props: ComponentPropsWithRef<"img">) {
  return (
    <img
      src="/logo.png"
      alt="千问大小姐"
      width={256}
      height={256}
      {...props}
    />
  );
}