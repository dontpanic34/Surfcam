"""Compare les vagues d'un rejeu (CSV de SURFCAM_RIDES_CSV) au bilan trié à la main.
Usage : python3 cmp_bilan.py bilan.txt rides.csv [marge_s]. T0 = heure de début de la session (à adapter)."""
import sys
T0=12*3600+20*60+12.8  # début partie 01, horloge du journal
def clk(s):
    h,m,x=s.split(':'); return int(h)*3600+int(m)*60+float(x)
def fmt(t):
    return "%02d:%02d:%04.1f"%(t//3600,t//60%60,t%60)
truth=[]
for l in open(sys.argv[1]):
    n,k,a,b,who=l.strip().split(';'); truth.append((int(n),T0+int(a)/1000,T0+int(b)/1000,who,k))
rides=[]
f=open(sys.argv[2]); hdr=f.readline().strip().split(';')
for l in f:
    r=dict(zip(hdr,l.strip().split(';')))
    if r['gardee']=='true': rides.append((clk(r['debut']),clk(r['fin']),r))
M=float(sys.argv[3]) if len(sys.argv)>3 else 3
hit=set(); used=set()
for n,a,b,who,k in truth:
    m=[i for i,(s,e,r) in enumerate(rides) if s<b+M and e>a-M]
    used.update(m)
    print("%-3d %s %s-%s %-8s %s"%(n,k[:3],fmt(a),fmt(b),who,"OK "+",".join(fmt(rides[i][0]) for i in m) if m else "RATÉE"))
fp=[i for i in range(len(rides)) if i not in used]
print("vraies attrapées: %d/%d ; fausses: %d / %d gardées"%(sum(1 for n,a,b,w,k in truth if any(s<b+M and e>a-M for s,e,r in rides)),len(truth),len(fp),len(rides)))
for i in fp:
    s,e,r=rides[i]; print("  FAUSSE %s-%s %s"%(fmt(s),fmt(e),r['raison']))
