// Owner panel. Plain JavaScript, no libraries, no inline handlers (CSP forbids them).
(() => {
  const $ = (sel, root = document) => root.querySelector(sel);
  const el = (tag, attrs = {}, ...kids) => {
    const n = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs)) {
      if (k === 'class') n.className = v;
      else if (k === 'text') n.textContent = v;
      else n.setAttribute(k, v);
    }
    for (const kid of kids) n.append(kid);
    return n;
  };
  const say = (text, bad = false) => {
    const m = $('#msg');
    m.textContent = text;
    m.className = bad ? 'bad' : 'ok';
  };

  async function api(method, path, body) {
    const opts = { method, credentials: 'same-origin', headers: {} };
    if (body !== undefined) {
      opts.headers['Content-Type'] = 'application/json';
      opts.body = JSON.stringify(body);
    }
    const res = await fetch('/owner/api' + path, opts);
    let data = {};
    try { data = await res.json(); } catch { /* empty body */ }
    if (res.status === 401) showLogin('انتهت الجلسة، سجّل الدخول من جديد.');
    if (!res.ok) throw new Error(data.error || `خطأ ${res.status}`);
    return data;
  }

  let accessRows=[],statusSeq=0;
  const sourceName=k=>k==='app'?'التطبيق':'الإدارة';
  function renderAccess(){
    const query=$('#access-query').value.trim().toLowerCase(),day=$('#access-date').value;
    $('#access-body').replaceChildren(...accessRows.filter(x=>{
      const d=new Date(x.stamp);
      return (!day||new Date(+d-d.getTimezoneOffset()*60000).toISOString().slice(0,10)===day)
        && (x.email+' '+x.ip).toLowerCase().includes(query);
    }).map(x=>el('tr',{},...[new Date(x.stamp).toLocaleString('ar'),sourceName(x.source),x.email||'—',x.ip,
      x.status===200?'ناجح':'رفض أو خطأ '+x.status].map(text=>el('td',{text})))));
  }
  $('#access-query').oninput=$('#access-date').onchange=renderAccess;
  async function refreshStatus(){
    if(document.hidden||!$('#tab-accounts').getClientRects().length)return;
    const seq=++statusSeq;
    try{
      const r=await api('GET','/server-status');
      if(seq!==statusSeq)return;
      const size=n=>(n/1073741824).toFixed(1);
      const meter=(label,[used,total],unit)=>el('div',{},el('b',{text:label+' '+used+' / '+total+' '+unit}),el('br'),el('progress',{value:used,max:total||1}));
      $('#server-health').replaceChildren(el('strong',{text:'الخادم متصل'}),
        r.cpu==null?el('span',{text:'المعالج غير متاح'}):meter('المعالج',[r.cpu,100],'%'),
        meter('الذاكرة',r.ram.map(size),'GiB'),meter('قرص البيانات',r.disk.map(size),'GiB'),
        el('bdi',{dir:'ltr',text:r.time}),el('span',{text:'مدة التشغيل '+Math.floor(r.uptime/86400)+' يوم و'+Math.floor(r.uptime/3600%24)+' ساعة و'+Math.floor(r.uptime/60%60)+' دقيقة'}));
      $('#access-count').textContent='آخر 24 ساعة · '+['app','owner'].map(k=>{
        const x=r.counts.find(c=>c.source===k)||{attempts:0,successes:0};
        return sourceName(k)+' '+x.successes+' ناجحة، '+(x.attempts-x.successes)+' مرفوضة أو فاشلة';
      }).join(' · ');
      accessRows=r.events;renderAccess();
    }catch{if(seq===statusSeq)$('#server-health').textContent='تعذر تحديث حالة الخادم'}
  }
  setInterval(refreshStatus,30000);
  function showLogin(note) {
    statusSeq++;accessRows=[];renderAccess();
    $('#server-health').replaceChildren();$('#access-count').textContent='';
    clearFailures();
    $('#app').classList.add('hidden');
    $('#login').classList.remove('hidden');
    $('#loginMsg').textContent = note || '';
  }

  function showApp(me) {
    $('#login').classList.add('hidden');
    $('#app').classList.remove('hidden');
    $('#who').textContent = `مرحباً، ${me.email}`;
    loadAccounts();
  }

  // ---- login ----------------------------------------------------------------------
  $('#loginForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const f = new FormData(e.target);
    $('#loginMsg').textContent = '';
    try {
      await api('POST', '/login', {
        email: f.get('email'), password: f.get('password'), code: f.get('code'),
      });
      e.target.reset();
      showApp(await api('GET', '/me'));
    } catch (err) {
      $('#loginMsg').textContent = err.message;
    }
  });

  $('#logout').addEventListener('click', async () => {
    try { await api('POST', '/logout'); } catch { /* already signed out */ }
    showLogin('');
  });

  // ---- tabs -----------------------------------------------------------------------
  // 'account' (one client's file) is opened from the accounts list, so the Accounts button stays marked.
  let editorDirty=false;
  window.addEventListener('beforeunload',e=>{if(editorDirty){e.preventDefault();e.returnValue='';}});
  function textEditor(channel,versions,work,pick,dirty){
    const mount=el('div',{class:'script-edit'});
    const action=(label,fn,main=false)=>{
      const button=el('button',{type:'button',text:label,class:main?'':'ghost'});
      button.onclick=async()=>{
        button.disabled=true;
        try{await fn();}catch(e){status.textContent=e.message;}
        finally{button.disabled=false;}
      };
      return button;
    };
    const status=el('p',{role:'status',class:'editor-status'});
    const versionsList=el('select',{'aria-label':'المقارنة مع'});
    for(const v of versions)versionsList.append(el('option',{value:v.id,text:'الإصدار #'+v.id+(v.id===channel.live?' · منشور':'')}));
    const choose=el('select',{'aria-label':'المسودات النصية'});
    choose.append(el('option',{value:'',text:'اختر مسودة محفوظة'}));
    for(const d of work)choose.append(el('option',{value:d.id,text:'#'+d.id+' · من الإصدار '+d.base+' · '+new Date(d.stamp).toLocaleString('ar')}));
    const edit=el('textarea',{id:'ros-input',dir:'ltr',spellcheck:'false',autocomplete:'off',autocorrect:'off',autocapitalize:'off',wrap:'off','aria-label':'نص سكربت الربط'});
    const paint=el('pre',{'aria-hidden':'true'});
    const gutter=el('pre',{class:'gutter','aria-hidden':'true'});
    const count=el('span');
    const output=el('pre',{dir:'ltr',class:'compare'});
    const stage=el('div',{class:'code-pane',dir:'ltr'},gutter,el('div',{class:'code-stack'},paint,edit));
    const box=el('div',{hidden:''});
    let base=0,clean='',original='',approved=null;
    const request=(name,id=base,params={})=>api('POST','/script-versions',{generation:channel.generation,action:name,id,...params});
    const reset=()=>!editorDirty||confirm('تجاهل التعديلات غير المحفوظة؟');
    const sync=()=>{paint.scrollTop=edit.scrollTop;paint.scrollLeft=edit.scrollLeft;gutter.scrollTop=edit.scrollTop;};
    const draw=()=>{
      const rows=edit.value.split('\n');
      gutter.textContent=rows.map((_,i)=>i+1).join('\n')+'\n ';
      paint.replaceChildren();
      const re=/(#[^\n]*|"(?:\\.|[^"\\])*"|\$[\w-]+|:[a-zA-Z-]+|\b[\w-]+(?==)|\b(?:add|remove|set|find|get)\b)/g;
      for(const row of rows) {
        let from=0;
        for(const m of row.matchAll(re)){
          const x=m[0],cls=x[0]==='#'?'remark':x[0]==='"'?'literal':x[0]==='$'?'variable':x[0]===':'?'verb':'prop';
          paint.append(row.slice(from,m.index),el('span',{class:cls,text:x}));from=m.index+x.length;
        }
        paint.append(row.slice(from),'\n');
      }
      paint.append(' ');sync();
      count.textContent='إصدار الأساس #'+base+' · '+rows.length+' سطر · '+new Blob([edit.value]).size+' بايت';
      editorDirty=edit.value!==clean;
      approved=null;
      make.disabled=true;
      output.hidden=true;
      status.textContent=editorDirty?'تغييرات غير محفوظة':'';
    };
    edit.onscroll=sync;
    edit.oninput=draw;
    edit.onkeydown=e=>{
      if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='s'){e.preventDefault();save.click();}
    };
    const load=async id=>{
      if(!reset())return;
      const r=await request('source',id);
      base=id;original=clean=edit.value=r.script;
      versionsList.value=channel.live;
      box.hidden=false;draw();edit.scrollTop=edit.scrollLeft=0;
      status.textContent='تم فتح نسخة آمنة ببيانات وهمية. لا تنفّذ المعاينة على الراوتر.';
    };
    const open=action('فتح محرر النصوص',async()=>{
      if(dirty())return say('احفظ تغييرات القوائم أولاً',true);
      await load(Number(pick.value));box.scrollIntoView({block:'nearest'});
    },true);
    const restore=action('فتح المسودة',async()=>{
      if(!choose.value||!reset())return;
      const r=await request('readText',Number(choose.value));
      const src=await request('source',r.base);
      original=src.script;base=r.base;box.hidden=false;clean=edit.value=r.body;draw();
      status.textContent='فُتحت المسودة #'+r.id;
    });
    const save=action('حفظ مسودة نصية',async()=>{
      const text=edit.value,id=base;
      const r=await request('saveText',id,{text});
      choose.insertBefore(el('option',{value:r.saved,text:'مسودة #'+r.saved+' · من الإصدار '+id}),choose.options[1]);
      choose.value=r.saved;
      if(base===id&&edit.value===text){clean=text;editorDirty=false;}
      status.textContent='حُفظت المسودة #'+r.saved+' دون نشر';
    },true);
    const diff=action('مقارنة',async()=>{
      const r=await request('preview',Number(versionsList.value));
      const a=r.script.split('\n'),b=edit.value.split('\n');
      if(b.length>300)throw Error('الحد الأقصى للمقارنة 300 سطر');
      const l=Array.from({length:a.length+1},()=>new Uint16Array(b.length+1));
      for(let i=a.length-1;i>=0;i--)for(let j=b.length-1;j>=0;j--)
        l[i][j]=a[i]===b[j]?1+l[i+1][j+1]:Math.max(l[i+1][j],l[i][j+1]);
      let i=0,j=0,plus=0,minus=0;output.replaceChildren();
      while(i<a.length||j<b.length){
        if(i<a.length&&j<b.length&&a[i]===b[j]){i++;j++;continue;}
        if(j===b.length||(i<a.length&&l[i+1][j]>=l[i][j+1])){
          output.append(el('span',{class:'minus',text:'- '+(i+1)+'  '+a[i++]+'\n'}));minus++;
        }else{output.append(el('span',{class:'plus',text:'+ '+(j+1)+'  '+b[j++]+'\n'}));plus++;}
      }
      output.hidden=false;
      status.textContent='مضاف '+plus+' · محذوف '+minus;
      if(!plus&&!minus)output.textContent='لا اختلافات';
    });
    const check=action('تحقق ومعاينة',async()=>{
      const text=edit.value,id=base;
      const r=await request('validate',id,{text});
      if(text!==edit.value||id!==base)return;
      if(r.error){
        approved=null;make.disabled=true;status.textContent=r.error;
        if(r.line){
          const rows=text.split('\n');
          const start=rows.slice(0,r.line-1).reduce((n,x)=>n+x.length+1,0);
          edit.focus();edit.setSelectionRange(start,start+(rows[r.line-1]||'').length);
          edit.scrollTop=Math.max(0,(r.line-4)*22);
        }
        return;
      }
      approved=text;make.disabled=false;
      output.hidden=false;output.textContent=r.script;
      status.textContent='اجتاز فحص القالب. راجع المعاينة النهائية أدناه قبل إنشاء الإصدار. لم يُنفّذ على راوتر.';
    });
    const make=action('إنشاء إصدار دون نشر',async()=>{
      if(approved!==edit.value||!confirm('حفظ إصدار مستقل لعرضه في قائمة التجربة والنشر؟'))return;
      const text=approved,id=base;
      const r=await request('commitText',id,{text});
      if(r.error)throw Error(r.error);
      if(edit.value!==text||base!==id){status.textContent='أُنشئ إصدار #'+r.id+' للتعديلات السابقة';return;}
      editorDirty=false;await loadVersions(r.id);say('تم إنشاء الإصدار #'+r.id+' دون نشره');
    },true);
    const download=action('تنزيل النص',()=>{
      const url=URL.createObjectURL(new Blob([edit.value],{type:'text/plain;charset=utf-8'}));
      el('a',{href:url,download:'ARAM-TEK-draft-'+base+'.txt'}).click();setTimeout(()=>URL.revokeObjectURL(url),5000);
    });
    box.append(el('p',{text:'حرّر النص بحرية واحفظه مسودة. للنشر يمكنك تغيير الفترات المدعومة وعدد محاولات قراءة الرد ($tries من 1 إلى 15) وإضافة تعليقات ورسائل :put أو :log info بنص إنجليزي بسيط ووقفات :delay من 1s إلى 5s بمجموع 10 ثوانٍ. أسطر الربط والهوية محمية. لا تلصق أسراراً.'}),
      count,stage,el('div',{class:'row'},save,download,action('استعادة نص الأساس',()=>{if(confirm('استعادة نص الأساس؟')){edit.value=original;draw();}})),
      el('div',{class:'row'},versionsList,diff,check,make));
    mount.append(el('h4',{text:'محرر RouterOS'}),el('div',{class:'row'},open,choose,restore),box,status,output);
    output.hidden=true;
    return mount;
  }
  async function loadVersions(selected){
    const root=$('#script-versions');
    const path='/script-versions';
    try {
      const {channel:c,versions,pilots,work}=await api('GET',path);
      const choice=(pairs,value)=>{
        const n=el('select');
        for(const [v,text] of pairs)n.append(el('option',{value:v,text}));
        if(value!=null)n.value=value;
        return n;
      };
      const pick=choice(versions.map(v=>[v.id,'#'+v.id+' · '+v.poll+' / '+v.binary+' · '+v.beat+' / '+v.keepalive+(c.live===v.id?' · منشور':'')]),selected??c.live);
      const poll=choice([['15m','15 دقيقة'],['30m','30 دقيقة'],['1h','ساعة'],['2h','ساعتان']]);
      const binary=choice([['12h','12 ساعة'],['1d','يوم'],['2d','يومان']]);
      const beat=choice([['30s','30 ثانية'],['1m','دقيقة']]);
      const keepalive=choice(['15s','20s','25s','30s'].map(x=>[x,x]));
      const target=choice(pilots.map(v=>[v.id,'#'+v.id+' · '+v.name+' · حساب '+v.account_id]));
      const source=el('textarea',{readonly:'',dir:'ltr',rows:12,'aria-label':'معاينة السكربت'});
      source.hidden=true;
      const load=()=>{
        const v=versions.find(v=>v.id===Number(pick.value));
        poll.value=v.poll;binary.value=v.binary;beat.value=v.beat;keepalive.value=v.keepalive;source.hidden=true;
      };
      pick.onchange=load;load();
      const dirty=()=>{
        const v=versions.find(v=>v.id===Number(pick.value));
        return poll.value!==v.poll||binary.value!==v.binary||beat.value!==v.beat||keepalive.value!==v.keepalive;
      };
      const editor=textEditor(c,versions,work,pick,dirty);
      const button=(action,text)=>{
        const n=el('button',{text,type:'button',class:action==='publish'?'':'ghost'});
        n.onclick=async()=>{
          if(editorDirty&&action!=='preview')return say('احفظ النص كمسودة أولاً',true);
          if(!['draft','cancel'].includes(action)&&dirty())return say('احفظ التغييرات كمسودة جديدة أولاً',true);
          const id=Number(pick.value);
          if(action==='pilot'&&!target.value)return say('اختر راوترًا لم يُربط بعد',true);
          if(['pilot','publish','cancel'].includes(action)&&!confirm(text+' · #'+id+'؟ لا يتغير أي راوتر مرتبط.'))return;
          n.disabled=true;
          try{
            const r=await api('POST',path,{action,id,generation:c.generation,poll:poll.value,binary:binary.value,beat:beat.value,keepalive:keepalive.value,target:Number(target.value)});
            if(action==='preview'){source.value=r.script;source.hidden=false;return;}
            say(action==='draft'?'حُفظت المسودة رقم '+r.id:'تم تحديث قناة النشر');
            await loadVersions(r.id);
          }catch(e){say(e.message,true);}
          finally{n.disabled=false;}
        };
        return n;
      };
      root.replaceChildren(el('h3',{text:'سكربت الربط · الإصدار المنشور #'+c.live}),
        el('p',{text:'خصّص مواعيد النسخ في قالب الربط. لا تتغير الراوترات المرتبطة. النسخة الثنائية الافتراضية يومية، وقد يدمج الخادم النسخ المتقاربة.'}),
        el('div',{class:'version-fields'},el('label',{},'الإصدار',pick),el('label',{},'فحص تغيّر الإعدادات',poll),
          el('label',{},'إرسال النسخة الثنائية',binary),
          el('label',{},'نبض اتصال الراوتر',beat),el('label',{},'WireGuard Keepalive',keepalive)),
        el('p',{text:'النبض كل 30 ثانية يضاعف عدد طلبات المراقبة مقارنة بالدقيقة. يبقى قياس استهلاك PPP كل 10 ثوانٍ.'}),
        el('div',{class:'row'},button('draft','حفظ كمسودة جديدة'),button('preview','معاينة ببيانات وهمية'),button('publish','نشر للربط الجديد')),
        source,editor,el('h4',{text:c.target?'تجربة الإصدار #'+c.pilot+' على الراوتر #'+c.target:'اختبار قبل النشر'}),
        el('p',{text:'التجربة تخص طلب السكربت التالي لراوتر مسجّل لم يكتمل ربطه. النشر يلغي التجربة. للرجوع اختر إصدارًا سابقًا وانشره. السكربتات الصادرة مسبقًا تبقى صالحة حتى انتهاء رموزها.'}),
        ...(pilots.length?[target,button('pilot','تخصيص للتجربة')]:[el('p',{text:'لا توجد راوترات مسجّلة بانتظار الربط.'})]),
        ...(c.target?[button('cancel','إلغاء التجربة')]:[]));
    }catch(e){say(e.message,true);}
  }
  let setupBusy=false;
  async function loadSetup(reset=false){
    if(setupBusy)return;
    setupBusy=true;
    try{
      const d=await api('GET','/setup-center');
      const form=$('#setup-controls');
      if(reset||!form.childElementCount){
        const select=(values,chosen)=>{
          const n=el('select');
          for(const v of values)n.append(el('option',{value:v,text:v}));
          n.value=chosen;
          return n;
        };
        const timeout=select([4,6,10,15],d.policy.timeout);
        const retries=select([2,4,6,8],d.policy.retries);
        const publish=el('button',{text:'نشر الإعدادات'});
        const history=el('select');
        for(const p of d.history)history.append(el('option',{value:p.revision,text:'#'+p.revision+' · '+p.timeout+' ث · '+p.retries+' محاولات'}));
        history.onchange=()=>{
          const p=d.history.find(x=>x.revision===Number(history.value));
          timeout.value=p.timeout;
          retries.value=p.retries;
        };
        publish.onclick=async()=>{
          if(!confirm('تطبيق القيم على المحاولات الجديدة في التطبيقات المتوافقة؟'))return;
          publish.disabled=true;
          try{
            await api('POST','/setup-center',{revision:d.policy.revision,timeout:Number(timeout.value),retries:Number(retries.value)});
            say('تم النشر');
            form.replaceChildren();
            await loadSetup(true);
          }catch(e){say(e.message,true);}
          finally{publish.disabled=false;}
        };
        form.replaceChildren(el('label',{},'نسخ إعدادات إصدار سابق ',history),
          el('label',{},'مهلة الاتصال الأول بالثواني ',timeout),
          el('label',{},'محاولات التحقق النهائي ',retries),publish);
      }
      const tips={
        dns:'من الراوتر تحقق من حل اسم aramtek.tech ومن إعدادات IP > DNS واتصال الراوتر بالإنترنت.',
        network:'راجع IP > Addresses ومسارات main المتداخلة مع 10.99.0.0/16. لا تحذف مسارًا قبل تحديد مالكه.',
        wgkey:'قارن الرقم التسلسلي والمفتاح العام وعنوان wg-isp مع السجل الصحيح قبل الإصلاح.',
        secure:'تحقق من rest-secure في إعدادات خادم الويب على الراوتر.',
        wgport:'راجع المنفذ 13231 في قائمة أنفاق WireGuard. لا توقف أنفاق العميل.',
        certificate:'راجع ساعة الراوتر وصلاحية الشهادة وبصمتها وخدمة www-ssl.',
        tlsconflict:'تحقق من الرقم التسلسلي ومفتاح النفق. قد تكون الشهادة منسوخة أو تغيّرت بعد إعادة التثبيت.',
        rest:'راجع www-ssl في IP > Services وأدخل منفذ HTTPS الصحيح من شبكة الإدارة المحلية.',
        signature:'تحقق من توافق نسخة الخادم مع التطبيق ومفتاح التوقيع. لا تنفذ نصًا غير موثّق.',
        licence:'راجع الترخيص المخصص للرقم التسلسلي وتاريخ الانتهاء.',
        existing:'استخدم التحديث والإصلاح بعد مطابقة هوية الراوتر.',
        permission:'راجع بيانات الحساب وصلاحيات تنفيذ Fetch والإعداد على الراوتر.',
        version:'تحقق من إصدار RouterOS المتوافق مع المعالج (7.13 فأحدث).',
        reach:'تحقق من اتصال الهاتف بالراوتر ووصول الراوتر إلى خدمة HTTPS.',
        input:'أكمل البيانات المطلوبة على الهاتف ثم أعد المحاولة.',
        other:'اطلب من العميل وصف المرحلة ورسالة الخطأ بعد حجب المعلومات الحساسة.'
      };
      const names={secure:'REST الآمن',network:'تداخل شبكة النفق',wgkey:'هوية النفق',wgport:'منفذ مشغول',tlsconflict:'تعارض هوية الشهادة',rest:'منفذ HTTPS',signature:'توقيع السكربت',existing:'تثبيت موجود',licence:'الترخيص',Connect:'الاتصال والفحص الأولي',User:'مستخدم التطبيق',Link:'الربط',Access:'الوصول الآمن',Check:'التحقق النهائي',
        Running:'بدأت',Done:'اكتملت',Failed:'توقفت',Warning:'تحذير',none:'',dns:'حل اسم الخادم',reach:'الاتصال',permission:'بيانات الدخول أو الصلاحيات',certificate:'الشهادة',version:'إصدار النظام',input:'بانتظار إدخال',other:'سبب غير محدد'};
      const runs=new Map();
      for(const e of d.events){
        const k=e.account+'/'+e.run;
        if(!runs.has(k))runs.set(k,[]);
        runs.get(k).push(e);
      }
      const line=e=>[names[e.stage],names[e.state],names[e.reason]].filter(Boolean).join(' · ');
      const root=$('#setup-list');
      const open=new Set(Array.from(root.querySelectorAll('details[open]'),x=>x.dataset.run));
      const cards=[];
      let success=0,failed=0,pending=0;
      for(const [key,steps] of runs){
        const e=steps.at(-1);
        if(e.stage==='Check'&&e.state==='Done')success++;
        else if(e.state==='Failed'&&e.reason!=='input')failed++;
        else pending++;
        const result=e.stage==='Check'&&e.state==='Done'?'نجحت':e.state==='Failed'?'توقفت':'آخر تحديث';
        const card=el('details',{class:'card','data-run':key},el('summary',{text:
          'حساب '+e.account+' · '+(e.mode?'إصلاح':'تثبيت')+' · إصدار '+e.revision+' · '+result+' · '+line(e)+' · '+new Date(e.stamp).toLocaleString('ar')}));
        card.open=open.has(key);
        if(e.state==='Failed')card.append(el('p',{class:'setup-tip',text:tips[e.reason]||tips.other}));
        for(const x of steps)card.append(el('p',{text:x.seq+' — '+line(x)}));
        cards.push(card);
      }
      const summary=el('div',{class:'version-fields'});
      for(const [label,value] of [['نجحت',success],['أخفقت',failed],['غير مكتملة',pending],['نسبة النجاح للمحاولات المكتملة',success+failed?Math.round(100*success/(success+failed))+'%':'—']])
        summary.append(el('div',{class:'card'},el('strong',{text:String(value)}),el('div',{text:label})));
      root.replaceChildren(summary,el('p',{text:'الإصدار النشط '+d.policy.revision+' · آخر المحاولات المشتركة ('+runs.size+' من 50 كحد أقصى)'}),...cards);
    }catch(e){say(e.message,true);}
    finally{setupBusy=false;}
  }
  setInterval(()=>{
    const tab=$('#tab-setup');
    if(!document.hidden && tab?.getClientRects().length)loadSetup();
  },10000);
  function showTab(tab) {
    document.querySelectorAll('nav button').forEach((x) => {
      if (x.dataset.tab === (tab === 'account' ? 'accounts' : tab)) x.setAttribute('aria-current', 'page');
      else x.removeAttribute('aria-current');
    });
    for (const name of ['accounts', 'account', 'audit', 'routers', 'releases', 'videos', 'prices','support','analytics','setup','failures']) $(`#tab-${name}`).classList.toggle('hidden', tab !== name);
    $('#backupPanel').classList.add('hidden');
    if (tab === 'setup') {loadSetup(true);if(!editorDirty)loadVersions();}
    if (tab === 'analytics') loadAnalytics();
    if (tab === 'releases') loadReleases();
    if (tab === 'videos') loadVideos();
    if(tab==='failures')loadFailures();
    if (tab === 'audit') loadAudit();
    if (tab === 'routers') loadRouters();
    if(tab==='support') refreshSupport(true).catch(e=>say(e.message,true)); if(tab==='prices') loadPrices();
    if (tab === 'accounts') loadAccounts();
  }
  document.querySelectorAll('nav button').forEach((b) => b.addEventListener('click', () => showTab(b.dataset.tab)));

  let failures=null,requestId=0;
  const reasonNames={locked:"حظر مؤقت",wrong:'كلمة المرور غير صحيحة',unknown:'البريد غير مسجل',invalid:'صيغة البريد غير صحيحة',
    disabled:'الحساب معطّل',pending:'بانتظار التفعيل',expired:'انتهى الترخيص',devices:'بلغ الحساب حد الأجهزة',limited:'محاولات كثيرة'};
  function clearFailures(){
    requestId++;failures=null;
    $('#failure-search').value='';$('#failure-rows').replaceChildren();$('#failure-count').textContent='';
  }
  function renderFailures(){
    if(!failures)return;
    const q=$('#failure-search').value.trim().toLowerCase();
    const rows=failures.rows.filter(x=>!q||x.email?.toLowerCase().includes(q)||(x.account&&('#'+x.account).includes(q)));
    $('#failure-count').textContent='خلال 24 ساعة: '+failures.today+' · النتائج المعروضة: '+rows.length;
    $('#failure-rows').replaceChildren(...rows.map(x=>el('tr',{},
      el('td',{text:dateText(x.stamp)}),el('td',{},el('bdi',{dir:'ltr',text:x.email||'—'})),
      el('td',{text:x.account?'#'+x.account:'—'}),el('td',{text:reasonNames[x.reason]||'غير معروف'}))));
  }
  async function loadFailures(){
    const id=++requestId;
    try{
      const result=await api('GET','/login-failures');
      if(id!==requestId)return;
      failures=result;renderFailures();
    }catch(e){if(id===requestId)$('#failure-count').textContent=e.message;}
  }
  $('#failure-search').oninput=renderFailures;
  $('#failure-reload').onclick=loadFailures;
  setInterval(()=>{if(!document.hidden&&$('#tab-failures').getClientRects().length)loadFailures();},15000);
  // ---- accounts -------------------------------------------------------------------
  let selected=0;
  async function showChat(id){
    const d=await api('GET','/support/'+id);
    if(selected!==id)return;
    const box=$('#messages'),old=box.textContent;
    box.replaceChildren(...d.messages.map(m=>el('p',{class:m.staff?'staff':'',text:(m.staff?'الدعم':'العميل')+' · '+new Date(m.stamp).toLocaleString('ar')+'\n'+m.body})));
    if(old!==box.textContent)box.scrollTop=box.scrollHeight;
  }
  async function refreshSupport(first=false){
    const d=await api('GET','/support');
    if(first){
      $('#notice').value=d.notice;
      const p=await api('GET','/push');
      $('#pushState').textContent=(p.configured?'FCM مهيأ':'FCM غير مهيأ')+' · الهواتف '+p.devices+' · آخر محاولة '+p.last;
    }
    $('#threads').replaceChildren(...d.threads.map(t=>{
      const name=(t.network_name||'')+' · '+t.email;
      const b=el('button',{class:t.staff?'ghost':'',text:(t.staff?'تم الرد · ':'بانتظار الرد · ')+name});
      b.onclick=()=>{selected=t.id;$('#reply').value='';$('#conversation').hidden=false;$('#chatName').textContent=name;$('#messages').replaceChildren();showChat(t.id).catch(e=>say(e.message,true))};return b
    }));
    if(!d.threads.some(t=>t.id===selected)){selected=0;$('#conversation').hidden=true}
    if(selected)await showChat(selected);
  }
  setInterval(()=>{if(!document.hidden&&!$('#tab-support').classList.contains('hidden'))refreshSupport().catch(()=>{})},8000);
  $('#publishNotice').onclick=async()=>{if(!confirm('تحديث الإعلان لجميع العملاء؟'))return;try{await api('POST','/support',{body:$('#notice').value});say('تم تحديث الإعلان')}catch(e){say(e.message,true)}};
  $('#answer').onclick=async()=>{const id=selected;if(!id)return;try{$('#answer').disabled=true;await api('POST','/support/'+id,{body:$('#reply').value});if(selected===id)$('#reply').value='';await refreshSupport()}catch(e){say(e.message,true)}finally{$('#answer').disabled=false}};
  function priceRow(p={}) {
    const rows=$('#priceRows');
    if(rows.children.length>=6) return say('الحد الأقصى ست باقات',true);
    const row=document.createElement('p');
    for(const [label,val,step,min,max] of [['عدد الراوترات ',p.routers??1,1,1,100],['المدة بالأشهر ',p.months,1,1,60],[' السعر بالدولار ',p.usd,0.01,0.01,100000]]) {
      const input=Object.assign(document.createElement('input'),{type:'number',step,min,max,required:true,value:val??''});
      const field=document.createElement('label'); field.append(label,input);row.append(field);
    }
    const del=Object.assign(document.createElement('button'),{type:'button',textContent:'حذف',className:'ghost'});
    del.onclick=()=>row.remove();row.append(del);rows.append(row);
  }
  async function loadPrices(){
    $('#publishPrices').disabled=true;
    try{ const {plans}=await api('GET','/prices');$('#priceRows').replaceChildren(); plans.forEach(priceRow);$('#publishPrices').disabled=false; }
    catch(e){say(e.message,true)}
  }
  $('#addPrice').onclick=()=>priceRow();
  $('#pricesForm').onsubmit=async e=>{
    e.preventDefault();
    const plans=Array.from($('#priceRows').children,row=>{const [r,m,p]=row.querySelectorAll('input');return {routers:r.valueAsNumber,months:m.valueAsNumber,usd:p.valueAsNumber}});
    if(!plans.length && !confirm('إخفاء جميع الأسعار؟'))return;
    try{await api('POST','/prices',{plans});say('تم نشر الأسعار');await loadPrices()}catch(e){say(e.message,true)}
  };
  let offers=[];
  let customers=[];
  const inTrash=()=>$('#accountFilter').value==='trash';
  const selectedAccounts=()=>customers.filter(x=>!x.card.hidden&&!x.pick.disabled&&x.pick.checked);
  function selection(){
    const n=selectedAccounts().length;
    const available=customers.filter(x=>!x.card.hidden&&!x.pick.disabled).length;
    $('#selectMatches').textContent=available>300?'تحديد أول 300':'تحديد المتاح ('+available+')';
    $('#selectMatches').disabled=!available;
    $('#moveAccounts').disabled=!n||n>300;
    $('#moveAccounts').textContent=(inTrash()?'استعادة':'نقل إلى السلة')+' ('+n+')';
  }
  function filterCustomers(){
    const q=$('#findCustomer').value.trim().toLowerCase(),mode=$('#accountFilter').value;
    let count=0;
    for(const {a,card,pick} of customers){
      const matches={empty:!a.router_count,clean:!a.protected,pending:!a.activated_at,
        none:!a.licences.length,expired:a.licences.some(l=>Date.parse(l.expires_at)<=Date.now())&&!a.licences.some(l=>l.active),
        disabled:a.disabled,locked:a.locked_until>Date.now(),trash:true};
      card.hidden=!!a.trash_until!==inTrash()||!!mode&&!matches[mode]||
        ![a.email,a.full_name,a.phone,a.network_name,'#'+a.id,...a.licences.map(l=>l.serial)].join(' ').toLowerCase().includes(q);
      pick.checked=false;
      if(!card.hidden)count++;
    }
    $('#matchCount').textContent='النتائج '+count;
    selection();
  }
  $('#findCustomer').oninput=$('#accountFilter').onchange=filterCustomers;
  $('#selectMatches').onclick=()=>{
    const available=customers.filter(x=>!x.card.hidden&&!x.pick.disabled).slice(0,300);
    const check=available.some(x=>!x.pick.checked);
    for(const x of customers)x.pick.checked=false;
    for(const x of available)x.pick.checked=check;
    selection();
  };
  $('#moveAccounts').onclick=async()=>{
    const rows=selectedAccounts(),restore=inTrash();
    if(!rows.length||!confirm((restore?'استعادة ':'نقل إلى السلة ثم حذف نهائي بعد 30 يوماً — ')+rows.length+' حساب\n'+rows.map(x=>x.a.email).join('\n')))return;
    $('#moveAccounts').disabled=true;
    try{
      await api('POST',restore?'/restore':'/trash',{ids:rows.map(x=>x.a.id)});
      await loadAccounts();say('تم تحديث '+rows.length+' حساب');
    }catch(e){say(e.message,true)}finally{selection()}
  };
  function customerRow(a){
    const pick=el('input',{type:'checkbox','aria-label':'تحديد '+a.email});
    pick.disabled=!a.trash_until&&a.protected;
    pick.onchange=selection;
    const card=a.trash_until?el('div',{class:'card'},el('bdi',{text:a.email+' · '+a.network_name}),
      el('p',{text:'الحذف النهائي بعد '+new Date(a.trash_until).toLocaleString('ar')})):accountCard(a);
    const line=el('div',{class:'row'},pick,el('span',{text:'الراوترات '+a.router_count}));
    if(!a.trash_until&&a.locked_until>Date.now()){
      const btn=el('button',{text:'رفع الحظر'});
      btn.onclick=async()=>{try{await api('POST','/accounts/'+a.id+'/unlock',{});await loadAccounts()}catch(e){say(e.message,true)}};
      line.append('محظور حتى '+new Date(a.locked_until).toLocaleTimeString('ar'),btn);
    }
    card.prepend(line);
    return {a,card,pick};
  }
  async function loadAccounts() {
    refreshStatus();
    try {
      const data = await api('GET', '/accounts');
      const rows=data.filter(a=>!a.trash_until);
      offers=(await api('GET','/prices')).plans;
      const all=rows.flatMap(a=>a.licences);
      $('#totals').replaceChildren(...['الحسابات '+rows.length,'بانتظار التفعيل '+rows.filter(a=>!a.activated_at).length,'تراخيص نشطة '+all.filter(l=>l.active).length,'ضمن المهلة '+all.filter(l=>l.grace).length].map(text=>el('span',{text})));
      const box = $('#accounts');
      box.replaceChildren();
      customers=data.map(customerRow);
      for (const x of customers)box.append(x.card);
      filterCustomers();
    } catch (err) {
      say(err.message, true);
    }
  }

  function versionBadge(dev) {
    if(!dev.build)return el('span',{class:'muted',text:'إصدار غير معروف'});
    const status=!dev.live_code?'':dev.live_code===dev.build?' · الإصدار المنشور':dev.live_code>dev.build?' · يتوفر تحديث':' · أحدث من المنشور';
    return el('span',{class:dev.live_code===dev.build?'ok':'muted'},
      el('bdi',{dir:'ltr',text:(dev.version_name?'v'+dev.version_name+' ':'')+'#'+dev.build}),status);
  }
  function accountCard(a) {
    const head = el('div', { class: 'row', style: 'justify-content:space-between' },
      el('div', {},
        el('h2', { text: `${a.network_name} — ${a.full_name}` }),
        el('div', { class: 'muted', text: `${a.email} · ${a.phone} · #${a.id}` }),
        el('div',{text:'أجهزة الدخول · '+(a.app_versions?.length??0)+' من '+a.effective_limit}),
        el('div',{class:'muted',text:a.app_versions?.length?'آخر إصدار أبلغ عنه كل جهاز':'لا يوجد جهاز مسجّل الدخول'}),
        ...(a.app_versions??[]).map(dev=>el('div',{},el('bdi',{text:dev.name}),' · ',versionBadge(dev))),
      ),
      el('div', { class: 'row' },
        fileButton(a),
        disableButton(a),
      ),
    );

    const card = el('div', { class: 'card' }, head);
    const deleteBtn=el('button',{type:'button',class:'ghost bad',text:'نقل إلى السلة'});
    const deletion=dangerZone(a);
    deletion.hidden=true;
    deleteBtn.onclick=()=>{
      deletion.hidden=!deletion.hidden;
      if(!deletion.hidden)deletion.querySelector('input').focus();
    };
    head.lastElementChild.append(deleteBtn);
    card.append(deletion);
    if (a.disabled) card.append(el('p', { class: 'bad', text: 'الحساب معطّل' }));
    if (!a.activated_at) {
      const act = el('button', { text: 'تفعيل الحساب' });
      act.addEventListener('click', async () => {
        try {
          await api('POST', `/accounts/${a.id}/activate`);
          say(a.licences.length ? 'تم تفعيل الحساب' : 'تم تفعيل الحساب. أضف ترخيصاً للسماح بإعداد الراوتر.');
          loadAccounts();
        } catch (err) { say(err.message, true); }
      });
      card.append(el('div', { class: 'row' }, el('p', { class: 'bad', text: 'بانتظار التفعيل: فعّله بعد التأكد من هويته' }), act));
    }

    const actions=el('details',{},el('summary',{text:'التراخيص ('+a.licences.length+') وإدارة الحساب'}));
    card.append(actions);
    if (!a.licences.length) {
      card.append(el('p', { class: 'muted', text: a.activated_at ? 'الحساب مفعّل وينتظر إضافة ترخيص لإعداد الراوتر.' : 'لا توجد تراخيص بعد.' }));
    }
    for (const l of a.licences) actions.append(licenceRow(l));

    actions.append(addLicenceForm(a.id));
    const msg=el('textarea',{maxlength:600,rows:3,placeholder:'رسالة خاصة لهذا الحساب فقط'});
    const notify=el('button',{type:'button',text:'إرسال إشعار'});
    notify.onclick=async()=>{
      if(!msg.value.trim()||!confirm('إرسال إلى '+a.email+'؟'))return;
      notify.disabled=true;
      try{
        const r=await api('POST','/push/'+a.id,{body:msg.value});
        msg.value='';say('في قائمة الإرسال إلى '+r.count+' جهاز')
      }catch(e){say(e.message,true)}finally{notify.disabled=false}
    };
    actions.append(el('details',{},el('summary',{text:'إشعار خاص'}),msg,notify));
    actions.append(el('details',{},el('summary',{text:'إعادة تعيين كلمة المرور'}),resetPasswordForm(a.id)));
    return card;
  }

  function disableButton(a) {
    const b = el('button', { class: 'ghost', text: a.disabled ? 'تفعيل الحساب' : 'تعطيل الحساب' });
    b.addEventListener('click', async () => {
      try {
        await api('POST', `/accounts/${a.id}/disabled`, { disabled: !a.disabled });
        say(a.disabled ? 'تم تفعيل الحساب' : 'تم تعطيل الحساب');
        loadAccounts();
      } catch (err) { say(err.message, true); }
    });
    return b;
  }

  function licenceRow(l) {
    const state = l.grace?'مهلة تجديد حتى '+new Date(Date.parse(l.expires_at)+259200000).toLocaleString('ar'):l.status==='pending' ? (l.serial?'محجوز بانتظار الربط':'متاح للربط') : l.active ? 'نشط' : 'منتهٍ أو موقوف';
    const days = el('input', { name: 'days', type: 'number', min: '1', max: '3650', value: '30', placeholder: 'أيام', style: 'flex:0 0 90px' });
    const btn = el('button', { text: 'تمديد' });
    btn.addEventListener('click', async () => {
      try {
        const r = await api('POST', `/licences/${l.id}/extend`, { days: Number(days.value) });
        say(r.pending_days ? `مدة الترخيص عند الربط ${r.pending_days} يوماً` : `تم التمديد حتى ${new Date(r.expires_at).toLocaleDateString('ar')}`);
        loadAccounts();
      } catch (err) { say(err.message, true); }
    });
    return el('div', { class: 'lic row' },
      el('div', { style: 'flex:1 1 200px' },
        el('div', {}, l.serial ? el('code', { text: l.serial }) : el('span', { class: 'muted', text: 'بانتظار إضافة الراوتر من التطبيق' }), ' — ', el('span', { class: l.status==='pending'?'muted':l.active ? 'ok' : 'bad', text:(l.plan==='demo3'?'تجربة · ':'')+state })),
        el('div', { class: 'muted', text: l.status==="pending" ? `#${l.id} · ${l.pending_days} يوماً من أول ربط ناجح` : `#${l.id} · بدأ ${new Date(l.starts_at).toLocaleString("ar")} · ينتهي: ${new Date(l.expires_at).toLocaleString('ar')}` }),
      ),
      days, btn,
    );
  }

  function addLicenceForm(accountId) {
    const days = el('input', { name: 'days', type: 'number', min: '0', max: '3650', value: '30', placeholder: 'عدد الأيام', style: 'flex:0 0 120px' });
    const count=el('input',{type:'number',min:1,max:100,value:1,style:'width:70px'});
    const pick=el('select',{},el('option',{value:'',text:'تحديد يدوي'}));
    offers.forEach((p,i)=>pick.append(el('option',{value:i,text:(p.routers||1)+' راوتر · '+p.months+' شهر · $'+p.usd})));
    pick.onchange=()=>{const p=offers[pick.value];if(p){days.value=p.months*30;count.value=p.routers||1}};
    count.oninput=days.oninput=()=>pick.value='';
    const demo=el('button',{type:'button',class:'ghost',text:'تجربة مجانية · 30 يومًا لراوتر واحد'});
    demo.onclick=async()=>{try{demo.disabled=true;await api('POST',`/accounts/${accountId}/licences`,{demo:true});say('مُنحت تجربة لراوتر واحد لمدة 30 يومًا من أول ربط ناجح');loadAccounts()}catch(e){say(e.message,true);demo.disabled=false}};
    const btn = el('button', { type: 'button', text: 'منح التراخيص' });
    btn.addEventListener('click', async () => {
      try {
        if(!count.reportValidity()||!days.reportValidity()||Number(days.value)<1||Number(count.value)<1||!confirm('منح '+count.value+' ترخيص لمدة '+days.value+' يوماً لكل راوتر؟'))return;
        btn.disabled=true;
        await api('POST', `/accounts/${accountId}/licences`, { routers:Number(count.value), days: Number(days.value) });
        say('تم منح التراخيص. يبدأ كل ترخيص عند ربط راوتره.');
        loadAccounts();
      } catch (err) { btn.disabled=false; say(err.message, true); }
    });
    return el('div', { class: 'lic row' },pick, el('strong', { text: 'الراوترات' }), count, 'الأيام لكل راوتر', days, btn,demo);
  }

  function resetPasswordForm(accountId) {
    const pass = el('input', { type: 'password', placeholder: 'كلمة مرور جديدة', autocomplete: 'new-password' });
    const btn = el('button', { class: 'ghost', type: 'button', text: 'إعادة تعيين كلمة المرور' });
    btn.addEventListener('click', async () => {
      try {
        const r = await api('POST', `/accounts/${accountId}/password`, { password: pass.value });
        pass.value = '';
        say(r.vpn_pending?'تم تغيير كلمة المرور وإنهاء الجلسات؛ إلغاء مفاتيح VPN قيد إعادة المحاولة.':r.message,!!r.vpn_pending);
      } catch (err) { say(err.message, true); }
    });
    return el('div', { class: 'lic row' }, pass, btn);
  }

  $('#newAccount').addEventListener('submit', async (e) => {
    e.preventDefault();
    const f = new FormData(e.target);
    try {
      await api('POST', '/accounts', {
        full_name: f.get('full_name'), email: f.get('email'), phone: f.get('phone'),
        network_name: f.get('network_name'), password: f.get('password'),
      });
      e.target.reset();
      say('تم إنشاء الحساب. أضف له ترخيصاً بسيريال الراوتر.');
      loadAccounts();
    } catch (err) { say(err.message, true); }
  });

  // ---- one client's file ------------------------------------------------------------
  const fileState = { id: null, account: null, next: null };

  function fileButton(a) {
    const b = el('button', { text: 'ملف العميل' });
    b.addEventListener('click', () => openAccount(a.id));
    return b;
  }

  const kv = (pairs) => {
    const dl = el('dl', { class: 'kv' });
    for (const [k, v] of pairs) dl.append(el('dt', { text: k }), el('dd', {}, v));
    return dl;
  };
  const dateText = (iso) => (iso ? new Date(iso).toLocaleString('ar') : '—');

  async function openAccount(id) {
    try {
      const data = await api('GET', `/accounts/${id}`);
      const [actions, audit] = await Promise.all([api('GET', `/accounts/${id}/actions?limit=50`), api('GET', `/accounts/${id}/audit`)]);
      fileState.id = id;
      fileState.account = data.account;
      fileState.next = actions.next_before;
      renderAccountFile(data, actions, audit);
      showTab('account');
      window.scrollTo({ top: 0 });
    } catch (err) { say(err.message, true); }
  }

  function renderAccountFile(d, actions, audit) {
    const a = d.account;
    const box = $('#accountFile');
    const back = el('button', { class: 'ghost', type: 'button', text: '→ الحسابات' });
    back.addEventListener('click', () => showTab('accounts'));

    const flags = el('div', { class: 'row' });
    if (a.disabled) flags.append(el('span', { class: 'badge bad', text: 'معطّل' }));
    if (!a.activated_at) flags.append(el('span', { class: 'badge bad', text: 'بانتظار التفعيل' }));
    flags.append(el('span', { class: 'badge', text: d.vpn_allowed ? 'الـ VPN مسموح' : 'الـ VPN غير مسموح' }));

    const head = el('div', { class: 'card' },
      el('div', { class: 'row', style: 'justify-content:space-between' }, el('h2', { text: `${a.network_name} — ${a.full_name}` }), back),
      kv([
        ['البريد', el('code', { text: a.email })],
        ['الجوال', el('code', { text: a.phone })],
        ['رقم الحساب', el('code', { text: `#${a.id}` })],
        ['أُنشئ', dateText(a.created_at)],
        ['فُعّل', dateText(a.activated_at)],
      ]),
      flags,
    );

    // router(s)
    const routers = el('div', { class: 'card' }, el('h2', { text: 'الراوتر' }));
    if (!d.routers.length) routers.append(el('p', { class: 'muted', text: 'لم يضف العميل راوتراً بعد.' }));
    for (const r of d.routers) {
      const copies = el('button', { class: 'ghost', type: 'button', text: 'النسخ الاحتياطية' });
      copies.addEventListener('click', () => openBackups({ id: r.id, serial: r.serial, network_name: a.network_name }));
      routers.append(el('div', { class: 'lic' },
        el('div', { class: 'row' },
          el('span', { class: r.online ? 'ok' : 'bad', text: r.online ? 'متصل' : 'غير متصل' }),
          el('code', { text: r.serial ?? '—' }), el('code', { text: r.tunnel_ip }), copies),
        kv([
          ['آخر اتصال', dateText(r.last_seen)],
          ['الحالة الصحية', healthCell(r)],
          ['نسخ RSC', String(r.rsc_copies)],
          ['نسخ Backup', String(r.binary_copies)],
          ['آخر نسخة محفوظة', dateText(r.last_copy_at)],
          ['آخر فحص للنسخ', r.backup_checked_at ? dateText(r.backup_checked_at) : 'لم يرفع الراوتر نسخة بعد (يحتاج سكربت التسجيل الجديد)'],
        ])));
    }

    // licences, phones, devices
    const lic = el('div', { class: 'card' }, el('h2', { text: 'التراخيص' }));
    if (!d.licences.length) lic.append(el('p', { class: 'muted', text: 'لا توجد تراخيص.' }));
    for (const l of d.licences) lic.append(licenceRow({ ...l }));
    const people = el('div', { class: 'card' }, el('h2', { text: 'الأجهزة والهواتف' }));
    people.append(el('h3', { class: 'muted', text: 'أجهزة تسجيل الدخول' }));
    const cap=el('input',{type:'number',min:'1',step:'1',value:String(a.device_limit??d.default_limit),style:'width:95px','aria-label':'عدد الأجهزة المسموح بها'});
    const save=el('button',{type:'button',text:'حفظ الحد'});
    const reset=el('button',{type:'button',class:'ghost',text:'الافتراضي ('+d.default_limit+')'});
    async function changeDevice(path,body){
      try{const r=await api('POST','/accounts/'+a.id+'/'+path,body);await openAccount(a.id);say(r.vpn_pending?'أُلغيت الجلسة؛ إلغاء مفتاح VPN قيد إعادة المحاولة.':path==='end-session'?'تم إنهاء الجلسة وإلغاء اتصال VPN المرتبط بها.':'تم تحديث أجهزة الحساب',!!r.vpn_pending)}
      catch(e){say(e.message,true)}
    }
    save.onclick=()=>{if(cap.reportValidity()&&cap.value)changeDevice('device-limit',{limit:Number(cap.value)})};
    reset.onclick=()=>changeDevice('device-limit',{limit:null});
    people.append(el('div',{class:'row'},'الأجهزة المسموحة',cap,save,reset),
      el('p',{class:'muted',text:'المستخدم '+d.devices.length+' من '+(a.device_limit??d.default_limit)+' · إنهاء الجلسة يحرّر مكانًا ويلغي مفتاح VPN المرتبط بها.'}));
    if (!d.devices.length) people.append(el('p', { class: 'muted', text: 'لا يوجد جهاز مسجّل الدخول.' }));
    for (const dev of d.devices) {
      const end=el('button',{class:'ghost',type:'button',text:'إنهاء الجلسة'});
      end.onclick=()=>{if(confirm('إنهاء جلسة '+dev.name+' رقم '+dev.id+'؟'))changeDevice('end-session',{device:dev.id})};
      people.append(el('div', {class:'row'},end,'#'+dev.id, el('strong', { text: dev.name }), ' · ',versionBadge(dev),' · ', el('span', { class: 'muted', text: `آخر ظهور ${dateText(dev.last_seen)}` })));
    }
    people.append(el('h3', { class: 'muted', text: 'هواتف الـ VPN' }));
    if (!d.phones.length) people.append(el('p', { class: 'muted', text: 'لم يفعّل العميل الـ VPN.' }));
    for (const p of d.phones) people.append(el('div', {}, el('code', { text: p.tunnel_ip }), ' ', el('span', { class: p.on_hub ? 'ok' : 'muted', text: p.on_hub ? 'على الشبكة المركزية' : 'مسحوب من الشبكة' })));

    if (d.wgPeers) {
      people.append(el('h3',{text:'صلاحيات WireGuard على Ubuntu'}));
      for (const p of d.wgPeers) {
        const line=el('div',{class:'row'},p.role==='router'?'راوتر':'هاتف',el('code',{text:p.ip}));
        for (const [action,label] of [[p.blocked?'enable':'disable',p.blocked?'رفع الحظر':'تعطيل المفتاح'],['remove','إزالة الربط']]) {
          const btn=el('button',{type:'button',class:'ghost',text:label});
          btn.addEventListener('click',async()=>{
            if (!confirm(label+' — '+p.ip+(action==='remove'?'؟ سيلزم التسجيل مجدداً.':'؟'))) return;
            btn.disabled=true;
            try { await api('POST','/accounts/'+a.id+'/wireguard',{id:p.id,role:p.role,action}); }
            catch(e) { alert(e.message); }
            finally { await openAccount(a.id); }
          });
          line.append(btn);
        }
        people.append(line);
      }
    }

    // what the client did in the app
    const acts = el('div', { class: 'card' },
      el('div', { class: 'row', style: 'justify-content:space-between' }, el('h2', { text: 'إجراءات العميل في التطبيق' }), el('span', { class: 'muted', text: `${d.actions_total} إجراء محفوظ` })));
    const table = el('table', {}, el('thead', {}, el('tr', {}, el('th', { text: 'الوقت' }), el('th', { text: 'الجهاز' }), el('th', { text: 'الإجراء' }))), el('tbody', { id: 'actionRows' }));
    const wrap = el('div', { class: 'table-wrap' }, table);
    const more = el('button', { class: 'ghost', type: 'button', text: 'عرض المزيد' });
    more.addEventListener('click', loadMoreActions);
    more.id = 'actionsMore';
    acts.append(wrap, more);
    if (!actions.actions.length) acts.insertBefore(el('p', { class: 'muted', text: 'لم يرسل التطبيق أي إجراء بعد (يحتاج إصداراً حديثاً من التطبيق).' }), wrap);

    // the server's own trail
    const trail = el('div', { class: 'card' }, el('h2', { text: 'سجل الخادم لهذا الحساب' }));
    const trailRows = audit.map((r) => el('tr', {}, el('td', { text: dateText(r.at) }), el('td', { text: r.actor }), el('td', { text: r.action }), el('td', { text: r.detail ?? '' })));
    trail.append(el('div', { class: 'table-wrap' }, el('table', {}, el('thead', {}, el('tr', {}, ...['الوقت', 'من', 'الإجراء', 'التفاصيل'].map((t) => el('th', { text: t })))), el('tbody', {}, ...trailRows))));

    box.replaceChildren(head, routers, lic, people, acts, trail, dangerZone(a));
    appendActions(actions.actions);
    $('#actionsMore').classList.toggle('hidden', !actions.next_before);
  }

  function appendActions(list) {
    const body = $('#actionRows');
    for (const r of list) {
      body.append(el('tr', {},
        el('td', { text: dateText(r.at) }),
        el('td', { text: r.device }),
        el('td', {}, r.label || r.action, ' ', r.router ? el('span', { class: 'badge', text: 'تعديل على الراوتر' }) : '', el('div', { class: 'muted' }, el('code', { text: r.action })))));
    }
  }

  async function loadMoreActions() {
    if (!fileState.next) return;
    try {
      const page = await api('GET', `/accounts/${fileState.id}/actions?limit=50&before=${fileState.next}`);
      fileState.next = page.next_before;
      appendActions(page.actions);
      $('#actionsMore').classList.toggle('hidden', !page.next_before);
    } catch (err) { say(err.message, true); }
  }

  function dangerZone(a) {
    const email=el('input',{type:'email',dir:'ltr',placeholder:'اكتب البريد للتأكيد',autocomplete:'off'});
    const btn=el('button',{type:'button',class:'ghost bad',text:'نقل إلى سلة المهملات'});
    btn.onclick=async()=>{
      if(email.value.trim()!==a.email)return say('تحقق من البريد',true);
      if(!confirm('تعطيل '+a.email+' وحذف كل بياناته وراوتراته وتراخيصه نهائياً بعد 30 يوماً؟'))return;
      btn.disabled=true;
      try{
        await api('POST','/trash',{ids:[a.id],confirm_email:a.email});
        clearFailures();fileState.id=null;fileState.account=null;
        showTab('accounts');say('يمكن استعادة الحساب من سلة المهملات خلال 30 يوماً');
      }catch(e){say(e.message,true);btn.disabled=false}
    };
    return el('div',{class:'card danger'},el('h2',{text:'سلة المهملات'}),
      el('p',{text:'يتوقف الدخول فوراً. تُحذف بيانات الحساب نهائياً بعد 30 يوماً.'}),email,btn);
  }

  async function loadAudit() {
    try {
      const rows = await api('GET', '/audit');
      const body = $('#auditRows');
      body.replaceChildren(...rows.map((r) => el('tr', {},
        el('td', { text: new Date(r.at).toLocaleString('ar') }),
        el('td', { text: r.actor }),
        el('td', { text: r.action }),
        el('td', { text: r.detail ?? '' }),
      )));
    } catch (err) { say(err.message, true); }
  }

  // ---- routers ----------------------------------------------------------------------
  function remoteRemoval(r) {
    const g=r.removal;
    if(!g) return el('span',{class:'muted',text:'دون تفويض محلي'});
    const labels={changed:'تغيّرت الخطة. أعد التفويض محلياً',armed:g.seen?'جاهز':'بانتظار أول اتصال',pending:'بانتظار اتصال الراوتر',started:'بدأ التنفيذ، لا يوجد تأكيد نهائي',expired:'انتهى التفويض',
      confirmed:'وصل التأكيد',finalizing:'حذف بيانات الخادم',review:'يلزم فحص يدوي، لم يكتمل الحذف'};
    const box=el('div',{class:'card'},el('div',{text:labels[g.state]||g.state}),
      el('small',{text:'ينتهي التفويض '+new Date(g.expires).toLocaleString('ar')}));
    const account=g.scope==='account';
    const cancel=g.state==='pending';
    if(cancel || (g.state==='armed' && g.seen)) {
      const label=cancel?'إلغاء طلب التنظيف':account?'تنظيف الراوتر وحذف الحساب والتراخيص':'تنظيف الراوتر وحذف تسجيله ونسخه';
      const serial=el('input',{dir:'ltr',placeholder:'الرقم التسلسلي للتأكيد'});
      const email=el('input',{dir:'ltr',placeholder:'بريد الحساب للتأكيد'});
      if(!cancel) {
        box.append(el('p',{text:'تُحذف عناصر الخطة المحلية فقط. قد تبقى خدمات مشتركة. خذ نسخة مستقلة قبل المتابعة.'}),serial);
        if(account) box.append(email);
      }
      box.append(armedButton(label,'تأكيد '+label,async()=>{
        if(!cancel && (serial.value.trim()!==r.serial || (account && email.value.trim()!==r.email)))
          throw new Error('تحقق من بيانات التأكيد');
        await api('POST','/routers/'+r.id+'/removal',{serial:r.serial,scope:g.scope,owner:r.account_id,email:email.value.trim(),cancel,generation:g.generation});
        say(cancel?'أُلغي الطلب':'أُرسل الطلب. حدّث تبويب الراوترات لمتابعة الحالة.');
        await loadRouters();
      }));
    }
    return box;
  }

  function deleteRouterButton(r) {
    const btn = el('button', { class: 'ghost', text: 'حذف من الخادم فقط' });
    let armed = false;
    let resetTimer = null;
    btn.addEventListener('click', async () => {
      if (!armed) {
        armed = true;
        btn.textContent = 'اضغط للتأكيد';
        btn.classList.add('bad');
        resetTimer = setTimeout(() => { armed = false; btn.textContent = 'حذف من الخادم فقط'; btn.classList.remove('bad'); }, 4000);
        return;
      }
      clearTimeout(resetTimer);
      btn.disabled = true;
      try {
        await api('DELETE', `/routers/${r.id}`,{expected_revision:r.identity_revision});
        say(`حُذف الراوتر ${r.serial ?? r.id}`);
        loadRouters();
      } catch (err) {
        say(err.message, true);
        btn.disabled = false;
        armed = false;
        btn.textContent = 'حذف من الخادم فقط';
        btn.classList.remove('bad');
      }
    });
    return btn;
  }

  function healthCell(r) {
    const parts = [];
    if (r.cpu != null) parts.push(`معالج ${r.cpu}%`);
    if (r.mem_free_kb != null && r.mem_total_kb > 0) {
      const usedPct = 100 - Math.round((r.mem_free_kb * 100) / r.mem_total_kb);
      parts.push(`ذاكرة ${usedPct}%`);
    }
    return parts.length ? parts.join(' · ') : '—';
  }

  async function loadRouters() {
    try {
      const rows = await api('GET', '/routers');
      const body = $('#routerRows');
      function renderRouters(){
        const q=$('#findRouter').value.trim().toLowerCase(), mode=$('#routerFilter').value;
        const filtered=rows.filter(r=>[r.name,r.serial,r.email,r.network_name,r.tunnel_ip,r.id].join(' ').toLowerCase().includes(q)
          &&(!mode||({online:r.online,offline:!r.online,never:!r.last_seen,stale:Date.parse(r.last_seen)<=Date.now()-86400000,
            sync:!r.synced,backup:!r.backed_up})[mode]));
        $('#routerCount').textContent='النتائج '+filtered.length;
      body.replaceChildren(...filtered.map((r) => el('tr', {},
        el('td', {}, el('span', { class: r.online ? 'ok' : 'bad', text: r.online ? 'متصل' : 'غير متصل' })),
        el('td', {}, el('code', { text: r.serial ?? '—' })),
        el('td', {}, el('div', { text: r.network_name }), el('div', { class: 'muted', text: r.email })),
        el('td', {}, el('code', { text: r.tunnel_ip })),
        el('td', { text: r.last_seen ? new Date(r.last_seen).toLocaleString('ar') : 'لم يتصل بعد' }),
        el('td', { text: r.latency_ms != null ? `${r.latency_ms} ms` : '—' }),
        el('td', { text: healthCell(r) }),
        el('td', {}, el('div', { class: 'row' }, backupsButton(r), deleteRouterButton(r), remoteRemoval(r))),
      )));
      }
      $('#findRouter').oninput=$('#routerFilter').onchange=renderRouters;
      renderRouters();
    } catch (err) { say(err.message, true); }
  }

  async function loadAnalytics() {
    const box=$('#statsBody');
    const fmt=n=>Number(n||0).toLocaleString('en-US');
    const card=(title,...kids)=>el('div',{class:'card'},el('h2',{text:title}),...kids);
    const grid=(...kids)=>el('div',{class:'statsGrid'},...kids);
    const note=text=>el('p',{class:'muted',text});
    const table=(headers,rows)=>el('div',{class:'statsScroll'},el('table',{},
      el('thead',{},el('tr',{},...headers.map(text=>el('th',{text})))),
      el('tbody',{},...rows.map(row=>el('tr',{},...row.map(text=>el('td',{text,dir:'auto'})))))));
    $('#statsRefresh').disabled=true;
    try {
      const d=await api('GET','/analytics');
      const sum=(n,k)=>d.days.slice(0,n).reduce((a,b)=>a+b[k],0);
      const metric=(title,value,caption)=>card(title,el('strong',{text:fmt(value),dir:'ltr'}),note(caption));
      const labels={direct:'مباشر أو غير معروف',other:'إحالة أخرى','/':'الرئيسية',guide:'الدليل',videos:'فيديوهات تعليمية',pricing:'الأسعار',terms:'الشروط',contact:'التواصل',about:'عن التطبيق',refund:'الاسترداد',privacy:'الخصوصية'};
      const top=(title,items,headers,keys)=>{
        const rows=Object.entries(items).sort((a,b)=>b[1][keys[0]]-a[1][keys[0]]);
        return card(title,rows.length?table(headers,rows.map(([k,v])=>[labels[k]||k,...keys.map(x=>fmt(v[x]))])):note('لم تُسجّل بيانات بعد'));
      };
      const daily=d.days.map(r=>[r.date,fmt(r.visit),fmt(r.unique),fmt(r.view),fmt(r.start),fmt(r.full)]);
      const chart=card('آخر ٧ أيام · الزيارات والتنزيلات الكاملة');
      const peak=Math.max(1,...d.days.slice(0,7).flatMap(r=>[r.visit,r.full]));
      for(const r of d.days.slice(0,7).reverse()){
        const bar=(k,label)=>el('div',{class:'statsBar '+k},el('progress',{max:peak,value:r[k],'aria-label':label+' '+r.date}),el('span',{text:fmt(r[k])}));
        chart.append(el('div',{class:'statsLine'},el('span',{text:r.date.slice(5),dir:'ltr'}),bar('visit','زيارات'),bar('full','تنزيلات')));
      }
      const details=el('details',{class:'card'},el('summary',{text:'التفاصيل اليومية • ٣٠ يوماً'}),table(['التاريخ','زيارات','زوار تقديرياً','مشاهدات','بدء APK','كاملة'],daily));
      box.replaceChildren(
        note('بتوقيت دمشق · '+d.days[0].date+' · الإحصائيات تبدأ من تفعيل التحديث'),
        grid(metric('زيارات اليوم',d.days[0].visit,'زوار تقديرياً اليوم: '+fmt(d.days[0].unique)),
             metric('تنزيلات APK الكاملة اليوم',d.days[0].full,'طلبات بدأت اليوم: '+fmt(d.days[0].start)),
             metric('نشطون خلال ٥ دقائق',d.active,'تقديري من مشاهدات الصفحات'),
             metric('إجمالي الزيارات',d.totals.visit,'مشاهدات الصفحات: '+fmt(d.totals.view)),
             metric('إجمالي التنزيلات الكاملة',d.totals.full,'بدء التنزيل منذ التحديث: '+fmt(d.totals.start)),
             metric('عدّاد الإصدارات الحالي',d.legacy,'كل مرات البدء للإصدارات المحفوظة، بما فيها السابقة')),
        card('ملخص الفترات',table(['الفترة','زيارات','مشاهدات','بدء APK','كاملة'],[1,7,30].map((n,i)=>[['اليوم','آخر ٧ أيام','آخر ٣٠ يوماً'][i],...['visit','view','start','full'].map(k=>fmt(sum(n,k)))]))),
        chart,details,
        top('الإصدارات • ٣٠ يوماً',d.versions,['الإصدار','مرات البدء','كاملة'],['start','full']),
        grid(top('مصادر الزيارة • ٣٠ يوماً',d.sources,['المصدر','زيارات','كاملة'],['visit','sourceFull']),
             top('صفحات الموقع • ٣٠ يوماً',Object.fromEntries(Object.entries(d.pages).map(([k,n])=>[k,{n}])),['الصفحة','مشاهدات'],['n'])),
        card('كيف تُحسب الأرقام؟',note('تبدأ زيارة جديدة بعد ٣٠ دقيقة من الخمول أو عند منتصف الليل. تتأثر تقديرات الزوار بالشبكات المشتركة وتبدّل العنوان وإعادة تشغيل الخدمة. تُستبعد المعاينات والروبوتات المعروفة من العدادات الجديدة.'),
             note('التنزيل الكامل يعني انتهاء الخادم من إرسال الملف في استجابة واحدة. لا يثبت حفظ الملف أو تثبيته. لا تُجمع أجزاء الاستكمال. يُنسب التنزيل إلى يوم البدء.'),
             note('لتمييز المجموعات استخدم رابطاً مثل https://aramtek.tech/?ref=whatsapp1 وغيّر الرقم حتى 999. يُنسب التنزيل لمصدر بداية الزيارة.')));
    } catch(e){box.replaceChildren(note(e.message));}
    finally { $('#statsRefresh').disabled=false; }
  }
  $('#statsRefresh').onclick=loadAnalytics;

  // ---- app releases ------------------------------------------------------------------
  let releaseMaxBytes = 100 * 1024 * 1024;
  let highestReleaseCode = 0;
  const mb = (n) => (n < 1048576 ? `${Math.max(1, Math.round(n / 1024))} KB` : `${(n / 1048576).toFixed(1)} MB`);

  function armedButton(label, confirmLabel, action) {
    const btn = el('button', { class: 'ghost', text: label });
    let armed = false;
    let timer = null;
    const reset = () => { armed = false; btn.textContent = label; btn.classList.remove('bad'); btn.disabled = false; };
    btn.addEventListener('click', async () => {
      if (!armed) {
        armed = true;
        btn.textContent = confirmLabel;
        btn.classList.add('bad');
        timer = setTimeout(reset, 4000);
        return;
      }
      clearTimeout(timer);
      btn.disabled = true;
      try { await action(); } catch (err) { say(err.message, true); reset(); }
    });
    return btn;
  }

  // ---- public tutorial videos ------------------------------------------------------
  const videoForm = $('#videoForm');
  const videoFile = $('#videoFile');
  const videoTitle = $('#videoTitle');
  const videoState = $('#videoState');
  const videoProgress = $('#videoProgress');
  const videoSubmit = $('#videoSubmit');
  let videoLimit, videoRequest = 0;

  function videoEntry(video) {
    const path = '/videos/' + video.id;
    const link = el('a', { href: path, target: '_blank', rel: 'noopener', dir: 'auto', text: video.title });
    const title = el('input', { value: video.title, dir: 'auto', maxlength: '120', required: '', 'aria-label': 'تعديل عنوان الفيديو' });
    const save = el('button', { type: 'submit', class: 'ghost', text: 'حفظ العنوان' });
    const remove = armedButton('حذف', 'تأكيد حذف الفيديو', async () => {
      await api('DELETE', path);
      say('تم حذف الفيديو من الموقع');
      await loadVideos();
    });
    remove.type = 'button';
    const form = el('form', { class: 'row' }, title, save, remove);
    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (!title.value.trim()) return say('اكتب عنوان الفيديو', true);
      save.disabled = true;
      try {
        await api('PATCH', path, { title: title.value.trim() });
        link.textContent = title.value = title.value.trim();
        say('تم تحديث عنوان الفيديو');
      } catch (err) { say(err.message, true); }
      finally { save.disabled = false; }
    });
    return el('article', { class: 'video-entry' },
      el('div', { class: 'row' }, link, el('span', { class: 'muted', text: new Date(video.created_at).toLocaleDateString('ar') + ' · ' + mb(video.size) })),
      form);
  }

  async function loadVideos() {
    const seq = ++videoRequest;
    try {
      const result = await api('GET', '/videos');
      if (seq !== videoRequest) return;
      videoLimit = result.max_bytes;
      $('#videoHint').textContent = 'MP4 حتى ' + mb(videoLimit) + ' للفيديو الواحد';
      const entries = result.videos.map(videoEntry);
      if (!entries.length) entries.push(el('p', { class: 'muted', text: 'لم تنشر أي فيديو بعد.' }));
      $('#videoRows').replaceChildren(...entries);
    } catch (err) { say(err.message, true); }
  }

  function videoMessage(text, bad = false) {
    videoState.textContent = text;
    videoState.className = bad ? 'bad' : 'ok';
  }
  videoForm.addEventListener('submit', event => {
    event.preventDefault();
    if (videoSubmit.disabled) return;
    const title = videoTitle.value.trim();
    const file = videoFile.files[0];
    if (!title) return videoMessage('اكتب عنوان الفيديو', true);
    if (!file?.size || !/\.mp4$/i.test(file.name)) return videoMessage('اختر ملف MP4 صالحًا', true);
    if (file.size > videoLimit) return videoMessage('حجم الفيديو يتجاوز ' + mb(videoLimit), true);
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/owner/api/videos');
    xhr.setRequestHeader('Content-Type', 'video/mp4');
    xhr.setRequestHeader('X-Video-Title', encodeURIComponent(title));
    xhr.responseType = 'json';
    videoProgress.value = 0;
    videoProgress.hidden = false;
    videoTitle.disabled = videoFile.disabled = videoSubmit.disabled = true;
    videoMessage('جارٍ الرفع…');
    xhr.upload.onprogress = ev => {
      if (!ev.lengthComputable) return;
      const pct = Math.floor(ev.loaded * 100 / ev.total);
      videoProgress.value = pct;
      videoMessage(pct < 100 ? 'جارٍ الرفع ' + pct + '%' : 'جارٍ التحقق من الملف…');
    };
    xhr.onload = () => {
      if (xhr.status === 401) showLogin('انتهت الجلسة، سجّل الدخول من جديد.');
      if (xhr.status !== 201) return videoMessage(xhr.response?.error || 'تعذّر نشر الفيديو', true);
      videoForm.reset();
      videoMessage('تم نشر الفيديو على الموقع');
      loadVideos();
    };
    xhr.onerror = xhr.onabort = () => videoMessage('انقطع الرفع. تحقّق من الاتصال وأعد المحاولة.', true);
    xhr.onloadend = () => {
      videoProgress.hidden = true;
      videoTitle.disabled = videoFile.disabled = videoSubmit.disabled = false;
    };
    xhr.send(file);
  });

  async function loadReleases() {
    $('#stableLink').textContent = `${location.origin}/download/app.apk`;
    try {
      const data = await api('GET', '/releases');
      releaseMaxBytes = data.max_bytes;
      highestReleaseCode=data.highest_version_code||0;
      $('#releaseMinCode').textContent='رقم إصدار جديد أكبر من '+highestReleaseCode;
      $('#releaseForm [name=version_code]').min=String(highestReleaseCode+1);
      const body = $('#releaseRows');
      if (!data.releases.length) {
        body.replaceChildren(el('tr', {}, el('td', { colspan: '7', class: 'muted', text: 'لم يُرفع أي إصدار بعد.' })));
        return;
      }
      body.replaceChildren(...data.releases.map((r) => {
        const actions = el('div', { class: 'row' });
        if (!r.active) {
          actions.append(armedButton('تعيين كحالي', 'اضغط للتأكيد', async () => {
            await api('POST', `/releases/${r.id}/activate`);
            say(`الإصدار ${r.version_name} هو الحالي الآن`);
            loadReleases();
          }));
          actions.append(armedButton('حذف', 'اضغط للتأكيد', async () => {
            await api('DELETE', `/releases/${r.id}`);
            say(`حُذف الإصدار ${r.version_name}`);
            loadReleases();
          }));
        }
        return el('tr', {},
          el('td', {}, el('strong', { text: r.version_name }), el('div', { class: 'muted', text: `code ${r.version_code}` }),
            r.notes ? el('div', { class: 'muted', text: r.notes }) : ''),
          el('td', { text: new Date(r.created_at).toLocaleString('ar') }),
          el('td', { text: mb(r.size) }),
          el('td', { text: String(r.downloads) }),
          el('td', {}, el('span', { class: r.active ? 'badge ok' : 'badge muted', text: r.active ? 'نشط' : 'مؤرشف' })),
          el('td', {}, el('code', { title: r.sha256, text: r.sha256.slice(0, 16) + '…' })),
          el('td', {}, actions),
        );
      }));
    } catch (err) { say(err.message, true); }
  }

  $('#releaseForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const form = e.target;
    const f = new FormData(form);
    const file = f.get('apk');
    if (!file || !file.size) return say('اختر ملف APK أولاً', true);
    if (!/\.apk$/i.test(file.name)) return say('الملف يجب أن يكون بصيغة .apk', true);
    if (file.size > releaseMaxBytes) return say(`الملف أكبر من الحد المسموح (${mb(releaseMaxBytes)})`, true);

    if(!Number.isSafeInteger(Number(f.get('version_code'))) || Number(f.get('version_code'))<=highestReleaseCode || Number(f.get('version_code'))>2100000000)
      return say('رقم الإصدار يجب أن يكون أكبر من '+highestReleaseCode+' وألّا يتجاوز 2100000000',true);
    const query = new URLSearchParams({
      version_name: String(f.get('version_name')).trim(),
      version_code: String(f.get('version_code')).trim(),
      notes: String(f.get('notes') ?? '').trim(),
    });
    const bar = $('#releaseProgress');
    const state = $('#releaseState');
    const submit = $('#releaseSubmit');
    const finish = () => { submit.disabled = false; bar.classList.add('hidden'); };

    submit.disabled = true;
    bar.value = 0;
    bar.classList.remove('hidden');
    state.textContent = 'جارٍ الرفع…';

    // fetch cannot report upload progress, so this one request uses XMLHttpRequest.
    const xhr = new XMLHttpRequest();
    xhr.open('POST', `/owner/api/releases?${query}`);
    xhr.withCredentials = true;
    try {
      const digest=await crypto.subtle.digest('SHA-256',await file.arrayBuffer());
      xhr.setRequestHeader('X-Apk-Sha256',Array.from(new Uint8Array(digest),n=>n.toString(16).padStart(2,'0')).join(''));
    } catch {
      finish(); state.textContent='';
      return say('تعذر فحص بصمة الملف. افتح لوحة المالك عبر HTTPS وأعد اختيار الملف.',true);
    }
    xhr.setRequestHeader('Content-Type', 'application/vnd.android.package-archive');
    xhr.upload.addEventListener('progress', (ev) => {
      if (!ev.lengthComputable) return;
      bar.value = (ev.loaded * 100) / ev.total;
      state.textContent = ev.loaded >= ev.total ? 'جارٍ فحص الملف…' : `${Math.round(bar.value)}%`;
    });
    xhr.addEventListener('load', () => {
      finish();
      let data = {};
      try { data = JSON.parse(xhr.responseText); } catch { /* not JSON */ }
      if (xhr.status === 401) return showLogin('انتهت الجلسة، سجّل الدخول من جديد.');
      if (xhr.status !== 201) { state.textContent = ''; return say(data.error || `فشل الرفع (${xhr.status})`, true); }
      state.textContent = '';
      form.reset();
      say(`نُشر الإصدار ${data.version_name}. SHA-256: ${data.sha256}`);
      loadReleases();
    });
    xhr.addEventListener('error', () => { finish(); state.textContent = ''; say('انقطع الاتصال أثناء الرفع، حاول مرة أخرى.', true); });
    xhr.send(file);
  });

  // ---- router backups: list, pick two, compare --------------------------------------
  const REASON = { first: 'أول نسخة', config_change: 'تغيّر في الإعدادات', scheduled: 'نسخة مجدولة', manual: 'يدوية' };
  const SOURCE = { app: 'توجد ملاحظة عن التغيير', external: 'تغيير دون مصدر مؤكد' };
  const CATEGORY = {
    users: 'المستخدمون', passwords: 'كلمات المرور', interfaces: 'الواجهات', firewall: 'Firewall', ip_pools: 'IP Pools',
    hotspot: 'Hotspot', pppoe: 'PPPoE', routes: 'Routes', network: 'الشبكة', wireless: 'اللاسلكي',
    queues: 'السرعات', system: 'النظام', other: 'أخرى',
  };
  const bk = { router: null, list: [], from: null, to: null, cats: new Set(), allCats: {} };
  const when = (iso) => new Date(iso).toLocaleString('ar');
  const kb = (n) => (n < 1048576 ? `${Math.max(1, Math.round(n / 1024))} KB` : `${(n / 1048576).toFixed(1)} MB`);

  function changeText(s) {
    if (!s) return '—';
    if (!s.total) return 'لا فرق في الإعدادات';
    const parts = [];
    if (s.added) parts.push(`+${s.added}`);
    if (s.removed) parts.push(`−${s.removed}`);
    if (s.modified) parts.push(`~${s.modified}`);
    const cats = Object.keys(s.categories ?? {}).filter((k) => k !== 'passwords').map((k) => CATEGORY[k] ?? k);
    return `${parts.join(' ')}${cats.length ? ` · ${cats.join('، ')}` : ''}`;
  }

  function backupsButton(r) {
    const b = el('button', { class: 'ghost', text: 'النسخ' });
    b.addEventListener('click', () => openBackups(r));
    return b;
  }

  async function openBackups(r) {
    try {
      const data = await api('GET', `/routers/${r.id}/backups`);
      bk.router = r;
      bk.list = data.backups;
      $('#backupChecked').textContent = data.checked_at ? `آخر مرة عرض فيها الراوتر نسخة: ${when(data.checked_at)}` : 'لم يرفع الراوتر أي نسخة بعد';
      bk.cats = new Set();
      const rscs = bk.list.filter((x) => x.kind === 'rsc' && x.origin_serial===bk.router.serial);
      bk.to = rscs[0]?.id ?? null;
      bk.from = rscs[1]?.id ?? null;
      $('#backupTitle').textContent = `نسخ الراوتر ${r.serial ?? r.id} — ${r.network_name}`;
      $('#backupPanel').classList.remove('hidden');
      renderBackupList();
      $('#diffBox').replaceChildren();
      if (bk.from && bk.to) await runCompare();
      else if (!bk.list.length) $('#diffBox').append(el('p', { class: 'muted', text: 'لا توجد نسخ بعد. يرفع الراوتر نسخته تلقائياً بعد التسجيل بالسكربت.' }));
      else $('#diffBox').append(el('p', { class: 'muted', text: 'تلزم نسختان (RSC) على الأقل للمقارنة.' }));
      $('#backupPanel').scrollIntoView({ behavior: 'smooth', block: 'start' });
    } catch (err) { say(err.message, true); }
  }

  function renderBackupList() {
    const radio = (name, id, checked, onPick) => {
      const i = el('input', { type: 'radio', name, style: 'flex:0 0 auto' });
      i.checked = checked;
      i.addEventListener('change', () => { onPick(id); bk.cats = new Set(); });
      return i;
    };
    $('#backupRows').replaceChildren(...bk.list.map((b) => {
      const isRsc = b.kind === 'rsc';
      const comparable=isRsc&&!!b.origin_serial;
      return el('tr', {},
        el('td', {}, comparable ? radio('bkfrom', b.id, b.id === bk.from, (id) => { bk.from = id; }) : ''),
        el('td', {}, comparable ? radio('bkto', b.id, b.id === bk.to, (id) => { bk.to = id; }) : ''),
        el('td', { text: when(b.created_at) }),
        el('td', {}, el('div',{text:isRsc?'RSC':'Backup'}),el('small',{text:b.origin_serial||'الرقم الأصلي غير مؤكد'})),
        el('td', {},
          el('div', { text: REASON[b.reason] ?? b.reason }),
          SOURCE[b.source] ? el('div', { class: b.source === 'external' ? 'bad' : 'ok', text: SOURCE[b.source] }) : '',
          b.note ? el('div', { class: 'muted', text: b.note }) : ''),
        el('td', { text: changeText(b.summary) }),
        el('td', { text: kb(b.size) }),
        el('td', {}, el('a', { href: `/owner/api/routers/${bk.router.id}/backups/${b.id}`, text: 'تنزيل' })),
      );
    }));
  }

  $('#compareBtn').addEventListener('click', () => { bk.cats = new Set(); runCompare(); });
  $('#backupClose').addEventListener('click', () => $('#backupPanel').classList.add('hidden'));

  async function runCompare() {
    if (!bk.from || !bk.to) return say('اختر نسختين للمقارنة', true);
    if (bk.from === bk.to) return say('اختر نسختين مختلفتين', true);
    const from=bk.list.find(b=>b.id===bk.from),to=bk.list.find(b=>b.id===bk.to);
    if(!from?.origin_serial||from.origin_serial!==to?.origin_serial)return say('اختر نسختين لهما نفس الرقم التسلسلي الأصلي',true);
    const q = new URLSearchParams({ from: bk.from, to: bk.to });
    if (bk.cats.size) q.set('category', [...bk.cats].join(','));
    try {
      const d = await api('GET', `/routers/${bk.router.id}/backups/diff?${q}`);
      if (!bk.cats.size) bk.allCats = d.summary.categories;
      renderDiff(d, q);
    } catch (err) { say(err.message, true); }
  }

  function renderDiff(d, q) {
    const box = $('#diffBox');
    const s = d.summary;
    const head = el('div', { style: 'margin-top:12px' },
      el('h2', { text: `من ${when(d.from.created_at)} إلى ${when(d.to.created_at)}` }),
      el('div', {},
        el('span', { class: 'ok', text: `+${s.added} مضاف` }), '  ',
        el('span', { class: 'bad', text: `−${s.removed} محذوف` }), '  ',
        el('span', { text: `~${s.modified} معدّل` }), '  ',
        el('span', { class: 'muted', text: `· ${s.sections.length} قسم` }),
      ),
    );

    // Category filter: the chips come from the unfiltered counts, so they stay put while one is selected.
    const chips = el('div', { class: 'chips noprint' });
    for (const [key, c] of Object.entries(bk.allCats)) {
      const chip = el('button', { class: 'ghost', type: 'button', 'aria-pressed': String(bk.cats.has(key)), text: `${CATEGORY[key] ?? key} (${c.added + c.removed + c.modified})` });
      chip.addEventListener('click', () => { if (bk.cats.has(key)) bk.cats.delete(key); else bk.cats.add(key); runCompare(); });
      chips.append(chip);
    }

    const csv = new URLSearchParams(q);
    csv.set('format', 'csv');
    const tools = el('div', { class: 'row noprint' },
      el('a', { href: `/owner/api/routers/${bk.router.id}/backups/diff?${csv}`, text: 'تصدير إلى Excel (CSV)' }),
      (() => { const b = el('button', { class: 'ghost', type: 'button', text: 'طباعة / حفظ PDF' }); b.addEventListener('click', () => window.print()); return b; })(),
    );

    const body = el('div', {});
    if (!d.sections.length) body.append(el('p', { class: 'muted', text: 'لا توجد فروقات في هذه الفئة.' }));
    if (d.truncated) body.append(el('p', { class: 'bad', text: 'النتيجة كبيرة، عُرض جزء منها فقط. استخدم فلتر الفئات لتضييقها.' }));
    const mark = { added: '+', removed: '−', modified: '~' };
    for (const sec of d.sections) {
      body.append(el('div', { class: 'sec-title' }, el('code', { text: sec.section }), ' ', el('span', { class: 'muted', text: CATEGORY[sec.category] ?? sec.category })));
      for (const c of sec.changes) {
        if (c.type === 'modified') {
          body.append(el('div', { class: 'chg chg-modified' }, el('span', { class: 'mark', text: '~' }),
            // The Arabic label sits in its own element: mixed in one block with the LTR line it scrambles the order.
            el('div', { style: 'min-width:0;flex:1 1 auto' },
              el('div', { class: 'pair' }, el('span', { class: 'lbl', text: 'قبل' }), el('div', { class: 'line', text: c.old })),
              el('div', { class: 'pair' }, el('span', { class: 'lbl', text: 'بعد' }), el('div', { class: 'line', text: c.text })),
              c.secret_changed ? el('div', { class: 'muted', text: 'تغيّرت كلمة سر أو مفتاح (القيمة غير معروضة)' }) : '')));
        } else {
          body.append(el('div', { class: `chg chg-${c.type}` }, el('span', { class: 'mark', text: mark[c.type] }), el('div', { class: 'line', text: c.text })));
        }
      }
    }
    box.replaceChildren(head, chips, tools, body);
  }

  // ---- start: is there already a session? ------------------------------------------
  api('GET', '/me').then(showApp).catch(() => showLogin(''));
})();
