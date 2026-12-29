// From the repo root: scala-cli run . -- --traces | node docs/render.mjs
// Scala supplies every answer, edge and outcome. The coordinates below are
// editorial choices for this particular six-field example, in SVG units.
import { readFileSync, writeFileSync } from 'node:fs'
import assert from 'node:assert/strict'

const file = name => new URL(name, import.meta.url)
const rows = readFileSync(0, 'utf8').trim().split(/\r?\n/).map(line => {
  const [policy, result, ...fields] = line.split('\t')
  assert.match(line, /^[\w=\t]+$/)
  return {policy, result, steps: fields.map(s => s.split('='))}
})
const paper = '#fbfaf7', ink = '#302637', plum = '#5b306e', edge = '#9b92a0'
const colors = {
  true:  ['Send',     '#05644f', '#dcf3e9'],
  false: ['Suppress', '#96364d', '#fbe7e9'],
  None:  ['No rule',  '#91530c', '#fff1d0']
}
const titles = {muted:'Muted?', dnd:'In DnD?', overrideDnD:'Override?', preference:'Preference?',
  directMessage:'Direct message?', mention:'Mentioned?'}
const answer = a => ({true:'Yes', false:'No'})[a] ?? a
const text = (x,y,s,fill=ink,size=17,weight=600) =>
  `<text x="${x}" y="${y+size*.34}" fill="${fill}" font-size="${size}" font-weight="${weight}">${s}</text>`
const rect = (x,y,w,h,fill,stroke='none',r=9,attr='') =>
  `<rect x="${x-w/2}" y="${y-h/2}" width="${w}" height="${h}" rx="${r}" fill="${fill}" stroke="${stroke}" ${attr}/>`
const line = (d,c=edge,width=2) => `<path d="${d}" stroke="${c}" stroke-width="${width}" fill="none"/>`
function frame(w,h,content) {
  return `<svg xmlns="http://www.w3.org/2000/svg" width="${w}" height="${h}" viewBox="0 0 ${w} ${h}" font-family="system-ui, sans-serif" text-anchor="middle" stroke-linejoin="round">
${rect(w/2,h/2,w,h,paper,'none',14)}
${content}
</svg>`
}
function save(name,w,h,content) {
  writeFileSync(file('figures/'+name+'.svg'),frame(w,h,content)+'\n')
}
function captioned(name,h,label,example,content) {
  const header = `<g text-anchor="start">${text(24,27,label,plum,19,700)}</g>` +
    `<g text-anchor="end">${text(796,27,example,ink,16,500)}</g>` +
    line('M24 53 H796','#dfdae1',1)
  save(name,820,h+54,header+'\n'+`<g transform="translate(0 54)">${content}</g>`)
}
function question(x,y,title,w=148,on=false) {
  return rect(x,y,w,40,on?plum:'#fff',on?plum:'#a89aae',9,'stroke-width="1.5"') +
    text(x,y,title,on?'white':ink,17)
}
function leaf(x,y,key) {
  const [label,fg,bg] = colors[key]
  return rect(x,y,118,38,bg,fg,19,'stroke-width="1.5"'+(key==='None'?' stroke-dasharray="5 4"':''))+
    text(x,y,label,fg)
}
function down(x,y,X,Y,a,on=false) {
  const mid = (y+Y)/2, left = X<x, dir=left?-1:1
  const label = answer(a), w = label.length*8+16
  const cx = (x+X)/2
  const c = on?plum:edge
  return line(`M${x} ${y+20} V${mid-7} q0 7 ${7*dir} 7 H${X-7*dir} q${7*dir} 0 ${7*dir} 7 V${Y-28}`,c,on?4:2)+
    `<path fill="${c}" d="M${X-5} ${Y-30}h10l-5 9Z"/>`+
    rect(cx,mid,w,24,paper)+text(cx,mid,label,on?plum:'#554f5f',15,650)
}
function right(x,X,y,label='',c=plum) {
  return line(`M${x} ${y}H${X-7}`,c,2.5)+`<path d="M${X-9} ${y-5}l9 5-9 5Z" fill="${c}"/>`+
    (label?text((x+X)/2,y-15,label,c,16):'')
}

const base = rows.filter(r=>r.policy==='base')
const revised = rows.filter(r=>r.policy==='revised')
const dnd = base.find(r=>r.steps.some(([q,a])=>q==='overrideDnD' && a==='false'))
assert.equal(base.length,7)
assert.equal(revised.length,8)

// Keep node positions fixed as the sixth path is inserted.
const columns = {r:287,r0:86,r1:455,r10:238,r11:603,r100:174,r101:324,r110:482,
  r111:697,r1110:488,r1111:679,r11110:549,r11111:736,r1000:64,r1001:280}
function draw(rows,highlight) {
  const edges = [], nodes = []
  function walk(rs,id='r',key='') {
    const i=id.length-1, x=columns[id], y=42+94*i
    assert(x,'Missing layout for '+id)
    const field = rs[0].steps[i]?.[0]
    const active = highlight && highlight.steps.slice(0,i).every(([q,a],j)=>rs[0].steps[j][1]===a) && i<=highlight.steps.length
    const attrs = `data-id="${id}" data-answer="${key}" data-count="${rs.filter(r=>r.result!=='None').length}"`
    if (!field) {
      assert.equal(rs.length,1)
      nodes.push(`<g ${attrs} data-result="${rs[0].result}">${leaf(x,y,rs[0].result)}</g>`)
      return
    }
    assert(rs.every(r=>r.steps[i][0]===field))
    nodes.push(`<g ${attrs} data-field="${field}">${question(x,y,titles[field],field==='directMessage'?183:149,active)}</g>`)
    const answers = [...new Set(rs.map(r=>r.steps[i][1]))]
    assert.equal(answers.length,2)
    answers.forEach((a,j)=>{
      const child=id+j
      edges.push(`<g data-to="${child}">${down(x,y,columns[child],y+94,a,active && highlight.steps[i]?.[1]===a)}</g>`)
      walk(rs.filter(r=>r.steps[i][1]===a),child,a)
    })
  }
  walk(rows)
  return edges.concat(nodes).join('\n')
}
const graph = draw(base,false)
captioned('trace',556,'Fold (cata)',`DnD on · ${dnd.steps.length} questions → ${colors[dnd.result][0]}`,draw(base,dnd))
const mentioned=base.find(r=>r.steps.some(([q,a])=>q==='mention' && a==='true'))
captioned('mention',556,'Fold (cata)',`DnD off · ${mentioned.steps.length} questions → ${colors[mentioned.result][0]}`,draw(base,mentioned))
// Make the distinction between leaves and inputs visible at the holes.
save('leaves',820,590,graph+'\n'+
  text(columns.r100,366,'8 inputs','#91530c',16)+text(columns.r11111,554,'2 inputs','#91530c',16))

// First encounter with a path, before the other rules have been introduced.
save('path',820,110,dnd.steps.map(([q,a],i)=>{
  const x=91+217*i
  return question(x,60,titles[q],140,true)+right(x+70,x+147,60,answer(a))
}).join('\n')+leaf(742,60,dnd.result))

// The first unfold replaces one pile with two smaller piles.
const rules = base.filter(r=>r.result!=='None')
const piles = ['true','false'].map(a=>rules.filter(r=>r.steps[0][1]===a))
captioned('split',223,'Unfold (ana)','Five rules → one question and two piles',
  question(410,37,'Muted?',151,true)+
  piles.map((rs,i)=>{
    const x=i?612:208
    const next=rs[0].steps[1]
    return down(410,37,x,120,String(!i),true)+
      rect(x,151,353,102,'#f2edf5')+
      text(x,131,rs.length+(i?' rules left':' rule left'),plum,19,700)+
      text(x,171,next?'Next question: '+titles[next[0]]:'No steps left → '+colors[rs[0].result][0],ink,17,500)
  }).join('\n'))

// Stop the slice at the next question. We have no preference rule on this path yet.
save('fork',820,206,
  question(413,43,'Override?',150,true)+down(413,43,209,132,'true')+
  down(413,43,614,132,'false')+leaf(209,132,'None')+leaf(614,132,'false')+
  text(209,178,'None',colors.None[1],16)+text(614,178,'Some(false)',colors.false[1],16))

// Substitute a continuation for each answer of ask(q.muted).
save('bind',820,210,
  text(167,25,'ask(q.muted)',plum,17)+text(643,25,'ask(q.muted).flatMap(next)',plum,17)+
  [167,643].map(x=>question(x,73,'Muted?',145,true)+down(x,73,x-86,167,'true')+down(x,73,x+86,167,'false')).join('')+
  rect(81,167,114,37,'#eee8f4','none',19)+text(81,167,'true')+
  rect(253,167,114,37,'#eee8f4','none',19)+text(253,167,'false')+
  right(341,460,103,'flatMap')+leaf(557,167,'false')+question(729,167,'In DnD?',139))

// Show fusion before introducing effects or a deferred program.
const divider = line('M24 105 H796','#dfdae1',1)
save('fusion',820,212,
  text(82,54,'Rules')+right(135,317,54,'Unfold (ana)')+
  question(410,54,'Fix',162,true)+right(503,660,54,'Fold (cata)')+leaf(738,54,dnd.result)+
  text(226,77,'grow',ink,15,500)+text(582,77,'select(read)',ink,15,500)+divider+
  text(82,158,'Rules')+right(135,660,158,'Fuse the unfold and the fold (hylo)')+
  leaf(738,158,dnd.result)+text(397,181,'Same grow and select(read), no intermediate tree',ink,15,500))

// The Writer log is precisely the path we supplied as a rule.
captioned('explain',171,'Why was it suppressed?', 'The same decision, with a log of the answers',
  text(71,38,'Id',plum)+right(131,659,38,'decide(read)')+leaf(738,38,dnd.result)+
  text(71,117,'Writer',plum)+rect(393,117,526,65,'#f2edf5')+
  dnd.steps.map(([q,a],i)=>{
    const x=[202,365,560][i]
    return text(x,117,q+'('+a+')',plum,16)+(i<2?right(x+62,x+110,117):'')
  }).join('')+text(667,117,'+',ink,19)+leaf(738,117,dnd.result))

// The deferred program is itself a result of the fused interpreter.
save('defer',820,212,
  text(82,54,'Rules')+right(135,660,54,'decide(read)')+leaf(738,54,dnd.result)+
  text(397,77,'Answer each question now',ink,15,500)+divider+
  text(82,158,'Rules')+right(135,317,158,'decide(later)')+
  question(410,158,'Free',162,true)+right(503,660,158,'foldMap(read)')+leaf(738,158,dnd.result)+
  text(226,181,'Lift the questions',ink,15,500)+text(582,181,'Answer them later',ink,15,500))

// Every node in the finite tree retains a summary of its own subtree.
function stats(rs) {
  const missing = rs.filter(r=>r.result==='None').length
  const questions = new Set(rs.flatMap(r=>r.steps.map((_,i)=>JSON.stringify(r.steps.slice(0,i))))).size
  return 'Stats('+[questions,rs.length-missing,missing].join(', ')+')'
}
const children = ['true','false'].map(a=>base.filter(r=>r.steps[0][1]===a).map(r=>({...r,steps:r.steps.slice(1)})))
captioned('annotations',256,'Keeping the fold at every node','Stats(questions, covered, missing)',
  down(410,88,188,165,'true')+down(410,88,632,165,'false')+
  [[410,45,base],[188,176,children[0]],[632,176,children[1]]].map(([x,y,rs])=>{
    const field=rs[0].steps[0]?.[0]
    return rect(x,y+18,194,95,'#f2edf5')+
      (field?question(x,y,titles[field],155,true):leaf(x,y,rs[0].result))+
      text(x,y+43,stats(rs),plum,16)
  }).join(''))

save('override',820,336,
  text(176,27,'Five rules',plum)+text(620,27,'Six rules',plum)+
  [176,620].map(x=>question(x,73,'Override?',148,true)+down(x,73,x-86,163,'true',true)+
    down(x,73,x+86,163,'false')+leaf(x+86,163,'false')).join('')+
  leaf(90,163,'None')+right(345,466,117,'+ 1 rule')+
  question(534,163,'Preference?',155,true)+
  text(174,226,'8 snapshots uncovered',ink,16,500)+
  down(534,163,408,257,'Everything',true)+down(534,163,659,257,'Mentions')+
  leaf(408,257,'true')+leaf(659,257,'None')+
  text(408,302,'4 newly covered',colors.true[1],16,500)+
  text(659,302,'4 still uncovered',colors.None[1],16,500))

// Embed both SVGs so the explorer also works directly from a downloaded file.
const source=file('index.html')
const html=readFileSync(source,'utf8')
const region=/<!-- diagrams -->[\s\S]*?<!-- end diagrams -->/
assert(region.test(html))
const diagrams=[graph,draw(revised,false)].map((g,i)=>
  `<svg viewBox="0 0 820 556" text-anchor="middle" stroke-linejoin="round" data-version="${i}" role="group" aria-label="Decision tree with ${5+i} rules">\n${g}\n</svg>`).join('\n')
writeFileSync(source,html.replace(region,`<!-- diagrams -->\n${diagrams}\n<!-- end diagrams -->`))
