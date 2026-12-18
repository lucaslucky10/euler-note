// What the tablet needs to reach this laptop: the addresses and the connection key (host: /api/d/connect).
import { el, api, ask, iconBtn, toast } from './util.js';

async function copy(t) {
  try { await navigator.clipboard.writeText(t); } catch {
    const a = el('textarea', { value: t, style: { position: 'fixed', opacity: 0 } }); document.body.append(a); a.select(); document.execCommand('copy'); a.remove();
  }
  toast('복사했어요.', { ms: 1200 });
}
const row = (label, value) => el('div.crow', null, el('small', null, label), el('code', null, value), iconBtn('COPY', '복사', () => copy(value)));

/** The "태블릿 연결" box. box.refresh() reads it again (after the Wi-Fi setting changed). */
export function connectBox() {
  const box = el('div.conn', null, el('p', null, '연결 정보를 읽는 중…'));
  box.refresh = async () => {
    const c = await api('/api/d/connect').catch(() => null);
    if (!c?.ok) { box.replaceChildren(el('p', null, '연결 정보를 읽지 못했어요.')); return; }
    const usb = el('button.pill', { onclick: async () => { usb.disabled = true; const j = await ask('/api/d/usb-key', {}); usb.disabled = false; if (j) toast(j.msg, { ms: 5000 }); } }, 'USB로 연결');
    box.replaceChildren(
      el('p', null, '태블릿 오일러 노트의 ⋯ → 설정 → 노트북 → 연결 주소와 키에 주소와 연결 키를 적어 주세요.'),
      ...c.addrs.map((a) => row('같은 Wi-Fi', a)),
      c.tailscale ? row('Tailscale', c.tailscale) : '',
      row('연결 키', c.token),
      !c.lan && !c.tailscale ? el('p', null, '주소는 설정에서 "같은 Wi-Fi로 태블릿 연결"을 켜면 나와요.') : '',
      c.lan_error ? el('p.bad', null, '같은 Wi-Fi 연결을 열지 못했어요. 다른 프로그램이 이 포트를 쓰고 있지 않은지 확인해 주세요.') : '',
      c.lan ? el('p', null, '처음 켤 때 Windows 방화벽 창이 뜨면 "허용"을 눌러 주세요. 그래도 안 되면 Windows 설정에서 이 Wi-Fi를 개인 네트워크로 바꿔 주세요.') : '',
      c.adb ? el('div.crow', null, el('small', null, 'USB 케이블'), el('p', null, 'USB 디버깅을 켠 태블릿을 케이블로 꽂고 누르면 주소와 키를 적지 않아도 돼요.'), usb) : '');
  };
  box.refresh();
  return box;
}
