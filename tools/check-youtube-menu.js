const assert = require('assert'), vm = require('vm'), fs = require('fs');
let onClick, onMutation, inserted, save;
class Element { closest(s) { return s.includes('ytLockup') ? menu : null; } }
const link = {href:'https://m.youtube.com/watch?v=abc'};
const card = {querySelectorAll:()=>[link]};
const menu = {closest:()=>card};
const title = {}, path = {setAttribute(){}};
const button = {addEventListener:(n,fn)=>save=fn};
const template = {cloneNode:()=>({classList:{add(){}},querySelector:s=>s.includes('Title') ? title : s.includes('menuitem') ? button : {querySelector:()=>path}})};
const list = {querySelector:s=>s.includes('streamshelf') ? inserted : template, insertBefore:item=>inserted=item};
const context = {window:{}, Element, URL, location:{href:'https://m.youtube.com/'},
 document:{documentElement:{},addEventListener:(n,f)=>onClick=f,querySelectorAll:()=>[list]},
 MutationObserver:class {constructor(f){onMutation=f} observe(){}},setTimeout:f=>{f();return 1;}};
vm.runInNewContext(fs.readFileSync('app/src/main/assets/youtube_save_menu.js','utf8'),context);
onClick({target:new Element()}); onMutation();
assert(inserted); assert.strictEqual(title.textContent,'StreamShelf에 저장');
save({preventDefault(){},stopPropagation(){}});
assert(context.location.href.includes('watch%3Fv%3Dabc'));
console.log('YouTube menu save passed');
