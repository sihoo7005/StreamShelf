const assert=require('assert'), fs=require('fs'), vm=require('vm');
let handler, mutation, inserted, save;
const link={href:'https://m.chzzk.naver.com/video/123'};
const card={querySelectorAll:()=>[link],parentElement:null};
const parent={parentElement:card,querySelector:()=>null,querySelectorAll:()=>[]};
const more={parentElement:parent,isConnected:true};
class Element {closest(s){return s.includes('_more_button_')?more:null}}
const icon={querySelector:()=>({setAttribute(){}})};
const template={cloneNode:()=>({querySelector:()=>icon,prepend(){},classList:{add(){}},addEventListener:(name,fn)=>save=fn})};
const menu={getClientRects:()=>[1],querySelector:s=>s==='.streamshelf-menu-save'?inserted:template,insertBefore:b=>inserted=b};
const context={window:{},URL,Element,location:{href:'https://m.chzzk.naver.com/'},document:{documentElement:{},addEventListener:(n,f)=>handler=f,querySelector:()=>menu},MutationObserver:class{constructor(f){mutation=f}observe(){}},setTimeout:f=>{f();return 1;}};
vm.runInNewContext(fs.readFileSync('app/src/main/assets/chzzk_save_menu.js','utf8'),context);
handler({target:new Element()}); mutation(); assert(inserted); assert.strictEqual(inserted.textContent,'StreamShelf에 저장');
save({preventDefault(){},stopPropagation(){}}); assert(context.location.href.includes('video%2F123')); console.log('CHZZK menu save passed');
