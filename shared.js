(() => {
 const kinds={homework:'Общее ДЗ',note:'Пометка админа',announcement:'Объявление'};
 const audiences={
  all:'Всем','1':'1-я подгруппа','2':'2-я подгруппа',
  'english-all':'Обе группы английского',
  'english-nikitina':'Группа Никитиной',
  'english-turdeeva':'Группа Тюрдеевой'
 };
 const englishAudiences=new Map(Array.from(by('english-teacher').options,
  option=>[option.value,option.dataset.homeworkAudience]).filter(([,audience])=>audience));
 const isEnglishAudience=audience=>audience.startsWith('english-');
 const lessonAudience=typeof englishLessonAudience==='function'?englishLessonAudience:
  teacher=>englishAudiences.get(teacher) || (teacher?'english-nikitina':'english-all');
 const dialog=by('shared-editor');
 const message=by('shared-message');
 const adminToggle=by('shared-admin-toggle');
 const adminActions=by('shared-admin-actions');
 const imageInput=by('shared-image');
 const imageCache=new Map();
 const imagePrefix='data:image/jpeg;base64,';
 const imageLimit=512*1024;
 let currentWeek='';
 let entries=[];
 let loadedAt=0;
 let pending=null;
 let canUndo=false;
 let draft=null;
 let preview=null;
 let busy=false;

 const isAdmin=()=>!by('admin-status').hidden;
 const isEditing=()=>isAdmin() && (adminToggle?.checked??true);
 function applies(post){
  if(isEnglishAudience(post.audience)){
   return post.audience==='english-all' || !englishTeacher || englishAudiences.get(englishTeacher)===post.audience;
  }
  return group==='all' || post.audience==='all' || post.audience===group;
 }
 const subjectKey=subject=>subject.replace(/\[\s*[12]\s*п\s*\/\s*гр\s*\]/gi,'').trim().toLocaleLowerCase('ru');
 const labelDate=day=>fmt(new Date(day+'T00:00:00Z'),{day:'numeric',month:'long'});

 function lessonFor(card){
  const {sharedDay,sharedSlot,sharedSubject,sharedGroups,sharedEnglishTeacher}=card.dataset;
  return {day:sharedDay,slot:sharedSlot,subject:subjectKey(sharedSubject),groups:sharedGroups,title:sharedSubject,
   english:englishAudiences.size>0 && isEnglishLesson(sharedSubject),
   teacher:sharedEnglishTeacher??'',englishAudience:lessonAudience(sharedEnglishTeacher)};
 }

 function matchSlot(post,cards){
  const exact=cards.filter(({lesson})=>lesson.slot===post.slot);
  return exact.length?exact:cards.length===1?cards:[];
 }

 function matchingCards(post,cards){
  const sameLesson=cards.filter(({lesson})=>lesson.day===post.day && lesson.subject===post.subject);
  if(!isEnglishAudience(post.audience)){
   return matchSlot(post,sameLesson.filter(({lesson})=>lesson.groups===post.groups));
  }
  const eligible=sameLesson.filter(({lesson})=>lesson.english);
  if('teacher' in post){
   const sameTeacher=eligible.filter(({lesson})=>lesson.teacher===post.teacher);
   const exact=sameTeacher.filter(({lesson})=>lesson.slot===post.slot);
   if(exact.length)return exact.length===1?exact:[];
   const sameGroup=eligible.filter(({lesson})=>lesson.englishAudience===post.audience && lesson.slot===post.slot);
   if(sameGroup.length===1)return sameGroup;
   return sameTeacher.length===1?sameTeacher:[];
  }
  if(post.audience==='english-all'){
   return [...englishAudiences.values(),'english-all'].flatMap(audience=>
    matchSlot(post,eligible.filter(({lesson})=>lesson.englishAudience===audience)));
  }
  return matchSlot(post,eligible.filter(({lesson})=>lesson.englishAudience===post.audience));
 }

 function addButton(parent,label,handler,disabled=false){
  const button=tag(parent,'button',label);
  button.type='button';
  button.disabled=disabled;
  button.onclick=handler;
  return button;
 }

 function showImage(container,post){
  if(!post.image && !post.hasImage)return;
  const image=tag(container,'img','');
  image.alt='Изображение к объявлению';
  image.loading='lazy';
  image.decoding='async';
  image.style.cssText='display:block;max-width:100%;height:auto;margin-top:8px;border-radius:10px';
  if(post.image){
   image.src=imagePrefix+post.image;
   return;
  }
  const id=post.id+':'+post.revision;
  let loading=imageCache.get(id);
  if(!loading){
   loading=request('/api/shared?image='+encodeURIComponent(post.id)+'&revision='+encodeURIComponent(post.revision));
   imageCache.set(id,loading);
   if(imageCache.size>12)imageCache.delete(imageCache.keys().next().value);
   loading.catch(()=>imageCache.delete(id));
  }
  loading.then(data=>{image.src=imagePrefix+data.image},()=>image.remove());
 }

 async function prepareImage(file){
  if(file.size>20*1024*1024)throw Error('Выбери картинку до 20 МБ.');
  const url=URL.createObjectURL(file);
  try{
   const image=new Image();
   image.src=url;
   await image.decode();
   const canvas=document.createElement('canvas');
   const context=canvas.getContext('2d',{alpha:false});
   for(const [limit,quality] of [[1800,.9],[1500,.82],[1100,.75],[800,.7]]){
    const scale=Math.min(1,limit/Math.max(image.naturalWidth,image.naturalHeight));
    canvas.width=Math.max(1,Math.round(image.naturalWidth*scale));
    canvas.height=Math.max(1,Math.round(image.naturalHeight*scale));
    context.fillStyle='#fff';
    context.fillRect(0,0,canvas.width,canvas.height);
    context.drawImage(image,0,0,canvas.width,canvas.height);
    const encoded=canvas.toDataURL('image/jpeg',quality);
    if(encoded.startsWith(imagePrefix)){
     const data=encoded.slice(imagePrefix.length);
     if(data.length<=4*Math.floor(imageLimit/3))return data;
    }
   }
   throw Error('Картинка слишком большая. Выбери другую.');
  }finally{
   URL.revokeObjectURL(url);
  }
 }

 function draftImage(){
  return {
   image:draft.image,
   hasImage:draft.image===undefined && Boolean(draft.existing?.hasImage),
   id:draft.id,
   revision:draft.existing?.revision
  };
 }

 function drawDraftImage(){
  if(!imageInput)return;
  const area=by('shared-image-preview');
  area.replaceChildren();
  const post=draftImage();
  showImage(area,post);
  by('shared-image-clear').hidden=!post.image && !post.hasImage;
 }

 function showEntry(container,post){
  const entry=tag(container,'div','');
  entry.className='shared-entry';
  entry.dataset.kind=post.kind;
  const heading=tag(entry,'div','');
  heading.className='shared-entry-head';
  tag(heading,'strong',kinds[post.kind]);
  const details=[];
  if(post.audience!=='all')details.push(audiences[post.audience]);
  if(post.kind==='announcement')details.push('по '+labelDate(post.expires));
  if(details.length)tag(heading,'span',details.join(' · ')).className='shared-entry-meta';
  if(post.kind==='homework'){
   const checkLabel=tag(entry,'label','');
   const check=tag(checkLabel,'input','');
   const localKey='shared-done:'+post.id;
   check.type='checkbox';
   check.checked=readLocal(localKey)===true;
   check.onchange=()=>saveLocal(localKey,check.checked);
   tag(checkLabel,'span',post.text);
  }else if(post.text)tag(entry,'p',post.text);
  if(post.kind==='announcement')showImage(entry,post);
  if(isEditing()){
   addButton(entry,'Изменить',()=>{
    const card=container.closest('article');
    openEditor(card?lessonFor(card):null,post);
   },busy).className='shared-edit';
  }
 }

 function draw(){
  const announcements=by('shared-announcements');
  announcements.replaceChildren();
  for(const post of entries.filter(post=>post.kind==='announcement' && applies(post)))showEntry(announcements,post);
  const cards=[...document.querySelectorAll('article[data-shared-day]')].map(card=>({card,lesson:lessonFor(card)}));
  const visible=new Map();
  // When the university moves a uniquely identifiable lesson, keep its entries with it.
  for(const post of entries.filter(post=>post.kind!=='announcement' && applies(post))){
   for(const {card} of matchingCards(post,cards)){
    if(!visible.has(card))visible.set(card,[]);
    visible.get(card).push(post);
   }
  }
  for(const {card,lesson} of cards){
   card.querySelector('.shared-card-posts')?.remove();
   card.querySelector('.shared-add')?.remove();
   const posts=visible.get(card) || [];
   if(posts.length){
    const area=tag(card,'div','');
    area.className='shared-card-posts';
    posts.forEach(post=>showEntry(area,post));
   }
   if(isEditing() && loadedAt){
    const add=addButton(card.querySelector('.lesson-title'),'＋',()=>openEditor(lesson),busy);
    add.className='shared-add';
    add.title='Добавить общее';
    add.setAttribute('aria-label','Добавить общее');
   }
  }
  if(adminActions)adminActions.hidden=!isEditing();
  by('shared-add-announcement').disabled=!isEditing() || !loadedAt || busy;
  by('shared-undo').disabled=!isEditing() || !canUndo || busy;
  by('shared-undo').hidden=!canUndo;
 }

 async function request(url,body){
  const initData=window.Telegram?.WebApp?.initData;
  const headers={Authorization:'tma '+initData};
  if(body)headers['Content-Type']='application/json';
  const response=await fetch(url,{headers,method:body?'POST':'GET',body:body?JSON.stringify(body):undefined});
  const result=await response.json();
  if(!response.ok){
   const error=new Error(result.error || 'Общие записи временно недоступны.');
   error.status=response.status;
   throw error;
  }
  return result;
 }

 async function refresh(force=false){
  const week=key(mondayOf(chosen));
  if(currentWeek!==week){
   currentWeek=week;
   entries=[];
   loadedAt=0;
   canUndo=false;
   message.textContent='';
  }
  draw();
  if(!window.Telegram?.WebApp?.initData)return;
  if(!force && (pending?.week===week || Date.now()-loadedAt<60000))return;
  const operation={week};
  pending=operation;
  try{
   const result=await request('/api/shared?date='+week);
   if(pending!==operation || currentWeek!==week)return;
   entries=result.posts;
   loadedAt=Date.now();
   canUndo=result.canUndo;
   message.textContent='';
   draw();
  }catch(error){
   if(pending===operation && currentWeek===week && isAdmin()){
    message.textContent=error instanceof TypeError?'Не удалось загрузить общие записи.':error.message;
   }
  }finally{
   if(pending===operation)pending=null;
  }
 }

 function showPreview(post){
  preview=post;
  by('shared-fields').hidden=Boolean(post);
  const pane=by('shared-preview');
  pane.hidden=!post;
  pane.replaceChildren();
  if(post){
   tag(pane,'strong',kinds[post.kind]+' · '+audiences[post.audience]);
   if(post.expires)tag(pane,'p','Показывать по '+labelDate(post.expires)+' включительно');
   if(post.text)tag(pane,'p',post.text);
   showImage(pane,post);
  }
  by('shared-review').hidden=Boolean(post);
  by('shared-publish').hidden=!post;
  by('shared-back').hidden=!post;
  by('shared-remove').hidden=Boolean(post) || !draft?.existing;
 }

 function setAudiences(current){
  const {lesson,existing}=draft;
  const select=by('shared-audience');
  const kind=by('shared-kind').value;
  const englishHomework=lesson?.english && kind==='homework';
  select.closest('label').hidden=Boolean(englishHomework);
  select.replaceChildren();
  if(englishHomework){
   const audience=existing?.kind===kind?existing.audience:lesson.englishAudience;
   tag(select,'option',audiences[audience]).value=audience;
   select.value=audience;
   return;
  }
  const choices=['all','1','2'].filter(value=>value==='all'||!lesson?.groups||lesson.groups.includes(value));
  for(const value of choices)tag(select,'option',audiences[value]).value=value;
  select.value=choices.includes(current)?current:lesson?.groups.length===1?lesson.groups:'all';
 }

 function openEditor(lesson,existing=null){
  if(!isEditing())return;
  draft={id:existing?.id || crypto.randomUUID(),lesson,existing};
  const kind=by('shared-kind');
  kind.value=existing?.kind || (lesson?'homework':'announcement');
  kind.querySelector('option[value="announcement"]').disabled=Boolean(lesson);
  by('shared-kind-label').hidden=!lesson;
  by('shared-expiry-label').hidden=Boolean(lesson);
  const todayKey=key(minskToday());
  const expires=by('shared-expires');
  expires.min=todayKey;
  expires.max=key(shift(minskToday(),366));
  expires.value=existing?.expires || todayKey;
  setAudiences(existing?.audience);
  by('shared-text').value=existing?.text || '';
  if(imageInput){
   imageInput.value='';
   by('shared-image-field').hidden=Boolean(lesson);
   drawDraftImage();
  }
  by('shared-title').textContent=lesson?'Общая запись к паре':'Объявление';
  by('shared-context').textContent=lesson?[labelDate(lesson.day),lesson.slot,lesson.title,lesson.english?lesson.teacher:''].filter(Boolean).join(' · '):'';
  by('shared-error').textContent='';
  showPreview(null);
  dialog.showModal();
 }

 function review(){
  const description=by('shared-text').value.trim();
  const kind=by('shared-kind').value;
  const audience=by('shared-audience').value;
  const expiry=by('shared-expires');
  const error=by('shared-error');
  if(draft.imageLoading){error.textContent='Подожди, картинка готовится.';return}
  const photo=kind==='announcement'?draftImage():null;
  if(!description && !photo?.image && !photo?.hasImage){
   error.textContent=photo?'Введи текст или добавь картинку.':'Введи текст.';
   by('shared-text').focus();
   return;
  }
  if(!draft.lesson && (!expiry.value || !expiry.checkValidity())){
   error.textContent='Выбери дату окончания.';expiry.focus();return;
  }
  error.textContent='';
  if(draft.lesson){
   const {teacher,...lesson}=draft.lesson;
   const post={...lesson,kind,audience,text:description};
   if(kind==='homework' && isEnglishAudience(audience)){
    if(!draft.existing || draft.existing.kind!==kind)post.teacher=teacher;
    else if('teacher' in draft.existing)post.teacher=draft.existing.teacher;
   }
   showPreview(post);
  }else{
   showPreview({kind,audience,text:description,expires:expiry.value,...photo});
  }
  by('shared-publish').focus();
 }

 async function save(action){
  if(busy || !isEditing())return;
  const status=action==='undo'?message:by('shared-error');
  status.textContent='';
  const data=action==='undo'?{action}:{action,id:draft.id,revision:draft.existing?.revision??null,post:preview};
  busy=true;
  for(const button of dialog.querySelectorAll('button'))button.disabled=true;
  draw();
  try{
   await request('/api/shared',data);
   if(dialog.open)dialog.close();
   await refresh(true);
   if(!message.textContent)message.textContent={save:'Опубликовано.',delete:'Запись убрана.',undo:'Последняя правка отменена.'}[action];
  }catch(error){
   status.textContent=error instanceof TypeError?'Связь прервалась. Проверь, сохранилась ли запись.':error.message;
   if(error.status===409)await refresh(true);
  }finally{
   busy=false;
   for(const button of dialog.querySelectorAll('button'))button.disabled=false;
   draw();
  }
 }

 if(imageInput){
  imageInput.onchange=async()=>{
   const file=imageInput.files[0];
   imageInput.value='';
   if(!file || !draft || draft.lesson)return;
   const editor=draft;
   const operation={};
   editor.imageLoading=operation;
   const error=by('shared-error');
   error.textContent='Подготавливаю картинку…';
   try{
    const photo=await prepareImage(file);
    if(draft!==editor || editor.imageLoading!==operation)return;
    editor.image=photo;
    drawDraftImage();
    error.textContent='';
   }catch(failure){
    if(draft===editor && editor.imageLoading===operation){
     error.textContent=failure instanceof Error && !(failure instanceof DOMException)?
      failure.message:'Картинка не открылась. Попробуй JPG или PNG.';
    }
   }finally{
    if(editor.imageLoading===operation)editor.imageLoading=null;
   }
  };
  by('shared-image-clear').onclick=()=>{
   draft.image=null;
   draft.imageLoading=null;
   by('shared-error').textContent='';
   drawDraftImage();
  };
 }
 by('shared-add-announcement').onclick=()=>openEditor(null);
 by('shared-undo').onclick=()=>save('undo');
 by('shared-kind').onchange=()=>setAudiences(by('shared-audience').value);
 by('shared-review').onclick=review;
 by('shared-back').onclick=()=>showPreview(null);
 by('shared-publish').onclick=()=>save('save');
 by('shared-remove').onclick=()=>save('delete');
 by('shared-close').onclick=()=>dialog.close();
 if(adminToggle){
  adminToggle.checked=readLocal('admin-mode')===true;
  adminToggle.onchange=()=>{
   if(!isAdmin())return;
   saveLocal('admin-mode',adminToggle.checked);
   if(adminToggle.checked)refresh(true);
   else draw();
  };
 }
 dialog.addEventListener('cancel',event=>{if(busy)event.preventDefault()});
 document.addEventListener('schedule:view',()=>refresh());
 document.addEventListener('schedule:admin',()=>{
  if(pending){
   draw();
  }else refresh(true);
 });
 document.addEventListener('visibilitychange',()=>{if(!document.hidden)refresh()});
 if(window.Telegram?.WebApp)refresh();
 else by('telegram-sdk').addEventListener('load',()=>refresh(),{once:true});
})();
