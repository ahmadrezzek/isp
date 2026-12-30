// Common request boundaries. Malformed JSON must never be treated as an empty mutation.
export class RequestError extends Error {
  constructor(status,message){super(message);this.status=status;}
}

export function readJsonObject(req,maxBytes=65536){
  return new Promise((resolve,reject)=>{
    const chunks=[];let size=0,tooLarge=false;
    req.on('data',c=>{
      size+=c.length;
      if(size>maxBytes){tooLarge=true;chunks.length=0;reject(new RequestError(413,'body too large'));}
      else if(!tooLarge)chunks.push(c);
    });
    req.on('end',()=>{
      if(tooLarge)return;
      try{
        const parsed=JSON.parse(Buffer.concat(chunks).toString('utf8')||'{}');
        if(!parsed || typeof parsed!=='object'||Array.isArray(parsed))throw Error('object required');
        resolve(parsed);
      }catch{reject(new RequestError(400,'invalid JSON object'));}
    });
    req.on('aborted',()=>reject(new RequestError(400,'request aborted')));
    req.on('error',reject);
  });
}

// Origin is present on browser mutations; non-browser clients may omit it.
// Never trust a cross-site or sibling-origin request simply because it has a cookie.
export function ownerOriginAllowed(req,publicUrl){
  const site=req.headers['sec-fetch-site'];
  if(site==='cross-site'||site==='same-site')return false;
  const origin=req.headers.origin;
  if(origin===undefined)return true;
  try{
    return typeof origin==='string' && origin===new URL(publicUrl).origin;
  }catch{return false;}
}
