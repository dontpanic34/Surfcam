"""Mesure le vrai champ horizontal de l'image d'analyse à partir d'un journal : quand le gimbal tourne, de combien de
pixels glisse un surfeur immobile ? Usage : python3 hfov_mesure.py journal.txt"""
import sys,statistics as st
fr=[]
for l in open(sys.argv[1]):
    if not l.startswith('F;'): continue
    p=l.rstrip('\n').split(';')
    t=int(p[1]); yaw=float(p[2]); w=int(p[4]); hf=float(p[6]); z=float(p[7])
    bx=[]
    for b in p[9].split('|') if len(p)>9 and p[9] else []:
        v=b.split(',')
        if len(v)>=4:
            x1,y1,x2,y2=map(float,v[:4]); bx.append(((x1+x2)/2,(y1+y2)/2,y2-y1))
    fr.append((t,yaw,w,hf,z,bx))
ratios=[]
for a,b in zip(fr,fr[1:]):
    dt=(b[0]-a[0])/1e6
    if not (0.2<dt<0.8): continue
    dy=b[1]-a[1]
    if abs(dy)<0.8 or len(a[5])==0 or len(b[5])==0: continue
    # chaque boîte de a : partenaire de b de taille voisine ; on cherche le décalage commun
    for (x,y,h) in a[5]:
        c=[(abs(yy-y)+abs(hh-h)*2,xx) for (xx,yy,hh) in b[5] if abs(hh-h)<0.35*h and abs(yy-y)<max(15,h)]
        if not c: continue
        _,xx=min(c)
        r=(xx-x)/dy
        if 10<abs(r)<400: ratios.append(r)
neg=[r for r in ratios if r<0]; pos=[r for r in ratios if r>0]
dom=neg if len(neg)>=len(pos) else pos
m=abs(st.median(dom))
w=fr[0][2]
print("champ horizontal mesuré ≈ %.1f° · champ écrit dans le journal: %.2f°"%(w/m, fr[0][3]))
print("paires:",len(ratios),"signe dominant:",len(dom),"autres:",len(ratios)-len(dom))
print("px par degré tourné (médiane): %.0f"%m)
q=sorted(abs(r) for r in dom); n=len(q)
print("quartiles px/°: %.0f %.0f %.0f"%(q[n//4],q[n//2],q[3*n//4]))
