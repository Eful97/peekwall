import { networkInterfaces } from 'node:os';

const VIRTUAL = /vethernet|wsl|virtual|vmware|docker|vpn|tap|tun|tailscale|surfshark|bluetooth/i;

/** True for addresses a phone on the LAN could never reach. */
export function isLoopback(address: string): boolean {
  return address === '::1' || address === 'localhost' || address.startsWith('127.');
}

/** Best guess of this machine's LAN IPv4 (physical Wi-Fi/Ethernet before VPNs). */
export function lanAddress(): string | undefined {
  if (process.env.SM_PUBLIC_IP) return process.env.SM_PUBLIC_IP.trim();
  const found: Array<{ address: string; score: number }> = [];
  for (const [name, entries] of Object.entries(networkInterfaces())) {
    for (const entry of entries ?? []) {
      if (entry.family !== 'IPv4' || entry.internal || entry.address.startsWith('169.254.')) continue;
      let score = entry.address.startsWith('192.168.') ? 2 : 1;
      if (VIRTUAL.test(name)) score -= 2;
      found.push({ address: entry.address, score });
    }
  }
  return found.sort((a, b) => b.score - a.score)[0]?.address;
}
