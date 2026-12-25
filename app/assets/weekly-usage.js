/* Read the rendered plan card on ChatGPT's usage page. Return only metering fields. */
(() => {
  if (location.origin !== 'https://chatgpt.com' || !document.body) return null;
  const onUsage = /^\/settings\/usage\/?$/i.test(location.pathname) || /^#\/?settings\/usage\/?$/i.test(location.hash);
  if (!onUsage) return null;
  const compact = s => (s || '').replace(/[\u00a0\u202f]/g,' ').replace(/\s+/g,' ').trim();
  const visible = n => n.getClientRects().length && !n.closest('[aria-hidden="true"],form,textarea,[contenteditable=true],article,[data-message-id]');
  const week = /^(?:每周限额|每周上限|每週限額|每周使用限额|Weekly (?:usage )?limit)$/i;
  // The Chinese site puts the exact date and UTC offset in the countdown's title.
  function resetTime(raw) {
    const date=compact(raw).match(/(\d{4})年(\d{1,2})月(\d{1,2})日(?:星期[一二三四五六日天])?\s*(?:GMT|UTC)([+\-−])(\d{1,2})(?::(\d\d))?\s+(\d{1,2}):(\d\d):(\d\d)/);
    if (date) {
      const [,year,month,day,sign,zoneHours,zoneMinutes='0',hour,minute,second]=date;
      const offset=(sign==='+'?1:-1)*(Number(zoneHours)*60+Number(zoneMinutes));
      return Date.UTC(+year,month-1,+day,+hour,+minute,+second) - offset*60000;
    }
    const iso=raw.match(/\d{4}-\d\d-\d\dT\d\d:\d\d(?::\d\d(?:\.\d+)?)?(?:Z|[+-]\d\d:\d\d)/);
    if (iso) return Date.parse(iso[0]);
    return /^\d{10}(?:\d{3})?$/.test(raw) ? Number(raw)*(raw.length===10?1000:1) : 0;
  }
  const candidates = [];
  for (const n of document.querySelectorAll('h1,h2,h3,h4,h5,h6,p,span,div,strong,label,dt')) {
    if (n.childElementCount > 2 || !week.test(compact(n.textContent)) || !visible(n)) continue;
    let card = n;
    for (let k=0; card && k<7; k++,card=card.parentElement) {
      const text = compact(card.innerText);
      if (text.length > 230 || /应用限额|应用的使用限额|App limits|使用限额重置/i.test(text)) break;
      const left = text.match(/(?:剩余|剩餘|可用)\s*([0-9]+(?:[.,][0-9]+)?)\s*[%％]/i) || text.match(/([0-9]+(?:[.,][0-9]+)?)\s*[%％]\s*(?:left|remaining|剩余|剩餘)/i);
      if (!left) continue;
      const remaining=Number(left[1].replace(',','.'));
      if (!Number.isFinite(remaining) || remaining<0 || remaining>100) break;
      const relative=text.match(/((?:\d+\s*(?:天|日|小时|小時|分钟|分鐘|分|秒)\s*)+)后重置/) || text.match(/resets? in\s*((?:\d+\s*(?:days?|hours?|hrs?|minutes?|mins?|[dhms])\s*)+)/i);
      const countdown=relative ? compact(relative[1]) : '';
      let reset=0;
      for (const t of card.querySelectorAll('time[datetime],[data-reset-at],[data-resets-at],[title],[aria-label]')) {
        const raw = t.getAttribute('datetime') || t.getAttribute('data-reset-at') || t.getAttribute('data-resets-at') || t.title || t.getAttribute('aria-label') || '';
        const at=resetTime(raw);
        if (at>Date.now() && at-Date.now()<=604800000) { reset=at; break; }
      }
      if (countdown || reset || /重置|重设|重設|reset/i.test(text)) candidates.push({remaining,reset,countdown});
      break;
    }
  }
  if (!candidates.length || candidates.some(x => x.remaining !== candidates[0].remaining)) return null;
  const out=candidates.find(x=>x.reset) || candidates[0];
  const lines=document.body.innerText.split(/\r?\n/).map(compact);
  if(!lines.some(x=>/^(?:套餐限额|方案限制|方案限額|Plan limits|Plan usage|Usage limits)$/i.test(x)) && !lines.some(x=>/ChatGPT.{0,8}Codex.{0,24}(?:共用|共享|share)/i.test(x))) return null;
  const tier=lines.map(x=>x.match(/^ChatGPT\s+(Pro(?:\s+(?:100|200|500))?|Plus|Business|Go|Free|Team|Enterprise)$/i)).find(Boolean);
  out.plan=tier?tier[1]:'';
  const extra=lines.map(x=>x.match(/^(?:剩余额度|剩餘額度|Credits remaining|Credit balance|Remaining credits)\s*[:：]?\s*(\d+(?:\.\d+)?)$/i)).find(Boolean);
  out.balance=extra?extra[1]:'';
  return out;
})()
