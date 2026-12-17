const assert=require('assert'), fs=require('fs'), vm=require('vm');
for (const url of ['https://ci.me/@user/vods/123','https://ci.me/clips/456']) {
  let handler, mutation, inserted, save;
  const link={href:url};
  const kebab={closest:()=>link};
  class Element {closest(s){return s.includes('data-kebab-button') ? kebab : null}}
  const label={}, svg={firstChild:null,appendChild(){}};
  const template={cloneNode:()=>({classList:{add(){}},removeAttribute(){},setAttribute(){},querySelector:s=>s.includes('label_wrap')?label:svg,addEventListener:(n,f)=>save=f})};
  const menu={querySelector:s=>s.includes('streamshelf')?inserted:template,insertBefore:item=>inserted=item};
  const context={window:{},Element,URL,Date,location:{href:'https://ci.me/'},document:{documentElement:{},createElementNS:()=>({setAttribute(){}}),addEventListener:(n,f)=>handler=f,querySelectorAll:()=>[menu]},MutationObserver:class{constructor(f){mutation=f}observe(){}},setTimeout:f=>{f();return 1;}};
  vm.runInNewContext(fs.readFileSync('app/src/main/assets/cime_save_menu.js','utf8'),context);
  handler({target:new Element()});mutation();assert(inserted);assert.strictEqual(label.textContent,'StreamShelf에 저장');save({preventDefault(){},stopPropagation(){}});assert.strictEqual(context.location.href,'cafepocket-save://queue?url='+encodeURIComponent(url));
}
console.log('Cime VOD and clip menus passed');
