// One current, versioned book per account/router/board/subscriber. No PPP names,
// passwords, notes or RouterOS comments. Revisions and receipts commit together.
const id = x => typeof x==='string' && /^[0-9a-f]{32}$/.test(x);
const period = x => typeof x==='string' && /^(?!0000)[0-9]{4}-(0[1-9]|1[0-2])$/.test(x);
const obj = x => !!x && typeof x==='object' && !Array.isArray(x);
const exact = (o,keys) => obj(o) && Object.keys(o).sort().join(',')===keys;
const unit = x => typeof x==='string' && /^[\p{L}\p{Sc}][\p{L}\p{Sc}. ]{0,15}$/u.test(x);
function day(x){
  if(typeof x!=='string'||!/^\d{4}-\d{2}-\d{2}$/.test(x))return false;
  const t=Date.parse(x);
  return Number.isFinite(t)&&new Date(t).toISOString().slice(0,10)===x;
}
// Validate at six decimal places without summing binary fractions.
function micros(n){
  if(typeof n!=='number'||!Number.isFinite(n)||n<0||n>=1e15)return null;
  const [whole,frac='']=String(n).split('.');
  if(!/^\d+$/.test(whole)||!/^\d{0,6}$/.test(frac))return null;
  return BigInt(whole+frac.padEnd(6,'0'));
}
function validReceipt(s,mark){
  if(!exact(s,'a,currency,d,parts')||!unit(s.currency)||!day(s.d)||micros(s.a)===null||
     !Array.isArray(s.parts)||s.parts.length>512||!mark||mark==='U')return false;
  if(mark!=='P' && (s.currency!=='$'||s.a!==Number(mark.split('/')[1])||!s.parts.length))return false;
  if(!s.parts.length)return true;
  if(s.currency!=='$'||s.parts.at(-1)?.date!==s.d)return false;
  let sum=0n;
  for(const p of s.parts){
    if(!exact(p,'credit,date,quote,received,unit')||!day(p.date)||!unit(p.unit)||
       typeof p.quote!=='string'||micros(p.credit)===null||micros(p.received)===null)return false;
    if(p.quote){
      const [currency,rate,...extra]=p.quote.split('|');
      if(extra.length||!unit(currency)||['$','USD','US$','¤','NAN','INFINITY'].includes(currency.toUpperCase())||
        !/^(?:0|[1-9][0-9]{0,8})(?:\.[0-9]{0,5}[1-9])?$/.test(rate??'')||Number(rate)<=0)return false;
    }
    if(p.unit==='$'){if(p.credit!==p.received)return false;}
    else {
      const [currency,rate]=p.quote.split('|');
      if(currency!==p.unit||p.credit<=0||p.received<=0)return false;
      const fx=micros(Number(rate)),cash=micros(p.received),usd=micros(p.credit);
      if(!fx || (cash*1000000n/fx!==usd && (usd*fx+500000n)/1000000n!==cash))return false;
    }
    sum+=micros(p.credit);
  }
  return sum===micros(s.a);
}
function validBook(b){
  if(!exact(b,'from,legacy,months,receipts,removed')||!(b.from===''||period(b.from))||!id(b.legacy)||
     !obj(b.months)||!obj(b.receipts)||Object.keys(b.months).length>1200)return false;
  if(!Array.isArray(b.removed)||b.removed.length>1200||new Set(b.removed).size!==b.removed.length||
      b.removed.some(k=>!period(k)||Object.hasOwn(b.receipts,k)))return false;
  for(const [key,v] of Object.entries(b.months)){
    if(!period(key)||typeof v!=='string')return false;
    if(v==='P'||v==='U')continue;
    if(!/^\d{1,15}(?:\.\d{1,6})?\/\d{1,15}(?:\.\d{1,6})?$/.test(v))return false;
    const [due,credit]=v.split('/').map(Number);
    if(!(due>credit&&credit>0)||micros(due)===null||micros(credit)===null)return false;
  }
  return Object.entries(b.receipts).every(([k,s])=>period(k)&&validReceipt(s,b.months[k]));
}
export function paymentLedger(db){
  db.exec(`CREATE TABLE IF NOT EXISTS subscriber_payments(
    account INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    router INTEGER NOT NULL,serial TEXT NOT NULL,subject TEXT NOT NULL,
    revision INTEGER NOT NULL,book TEXT NOT NULL,updated TEXT NOT NULL,
    PRIMARY KEY(account,router,serial,subject));
    CREATE TABLE IF NOT EXISTS payment_changes(
    account INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    router INTEGER NOT NULL,serial TEXT NOT NULL,subject TEXT NOT NULL,
    operation TEXT NOT NULL,revision INTEGER NOT NULL,created TEXT NOT NULL,book TEXT NOT NULL,
    PRIMARY KEY(account,router,serial,subject,operation))`);
  const routerRow=db.prepare('SELECT serial FROM routers WHERE id=? AND account_id=?');
  const get=db.prepare('SELECT revision,book FROM subscriber_payments WHERE account=? AND router=? AND serial=? AND subject=?');
  const old=db.prepare('SELECT revision,book FROM payment_changes WHERE account=? AND router=? AND serial=? AND subject=? AND operation=?');
  const record=db.prepare('INSERT INTO payment_changes VALUES(?,?,?,?,?,?,?,?)');
  const upsert=db.prepare(`INSERT INTO subscriber_payments VALUES(?,?,?,?,?,?,?)
    ON CONFLICT(account,router,serial,subject) DO UPDATE SET book=excluded.book,revision=excluded.revision,updated=excluded.updated`);
  function read(scope,subject){
    const row=get.get(...scope,subject);
    return row?{subject,revision:row.revision,book:JSON.parse(row.book)}:{subject,revision:0};
  }
  return (account,router,b)=>{
    const serial=routerRow.get(router,account)?.serial;
    if(!serial||serial!==b?.serial)return null;
    const scope=[account,router,serial];
    if(exact(b,'serial,subjects')&&Array.isArray(b.subjects)&&b.subjects.length>=1&&b.subjects.length<=50&&
        b.subjects.every(id)&&new Set(b.subjects).size===b.subjects.length){
      return {records:b.subjects.map(key=>read(scope,key))};
    }
    if(!exact(b,'book,operation,revision,serial,subject')||!id(b.subject)||!id(b.operation)||
       !Number.isSafeInteger(b.revision)||b.revision<0||!validBook(b.book))return null;
    const key=[...scope,b.subject],bytes=JSON.stringify(b.book),now=new Date().toISOString();
    if(Buffer.byteLength(bytes)>120000)return null;
    db.exec('BEGIN IMMEDIATE');
    try {
      const prior=old.get(...key,b.operation),current=get.get(...key);
      if(prior ? (prior.book!==bytes||prior.revision!==b.revision+1||current?.revision!==prior.revision)
               : (current?.revision??0)!==b.revision){
        db.exec('ROLLBACK');
        return {conflict:true};
      }
      if(!prior){
        record.run(...key,b.operation,b.revision+1,now,bytes);
        upsert.run(...key,b.revision+1,bytes,now);
      }
      const saved=read(scope,b.subject);
      db.exec('COMMIT');
      return saved;
    } catch(e){db.exec('ROLLBACK');throw e;}
  };
}
