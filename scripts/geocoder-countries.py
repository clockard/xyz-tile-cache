import json, gzip, sys
src, out, tol, nd = sys.argv[1], sys.argv[2], float(sys.argv[3]), int(sys.argv[4])
def dp(pts, tol):
    if len(pts) <= 4: return pts
    keep=[False]*len(pts); keep[0]=keep[-1]=True; stack=[(0,len(pts)-1)]
    while stack:
        a,b=stack.pop(); ax,ay=pts[a]; bx,by=pts[b]; dx,dy=bx-ax,by-ay; L=dx*dx+dy*dy; best=-1; idx=-1
        for i in range(a+1,b):
            px,py=pts[i]
            t=0 if L==0 else max(0,min(1,((px-ax)*dx+(py-ay)*dy)/L))
            ex,ey=ax+t*dx-px, ay+t*dy-py; d=ex*ex+ey*ey
            if d>best: best=d; idx=i
        if idx>0 and best>tol*tol: keep[idx]=True; stack+= [(a,idx),(idx,b)]
    r=[p for p,k in zip(pts,keep) if k]
    return r if len(r)>=4 else pts
def ring(r): return [[round(x,nd),round(y,nd)] for x,y in dp(r,tol)]
feats=[]
for f in json.load(open(src))["features"]:
    p=f["properties"]; iso=p.get("ISO_A2_EH") if p.get("ISO_A2") in (None,"-99") else p["ISO_A2"]
    g=f["geometry"]; polys=g["coordinates"] if g["type"]=="MultiPolygon" else [g["coordinates"]]
    polys=[[ring(r) for r in poly] for poly in polys]
    feats.append({"type":"Feature","properties":{"iso":None if iso in (None,"-99") else iso.lower(),"name":p["NAME"],"wikidata":p.get("WIKIDATAID")},
                  "geometry":{"type":"MultiPolygon","coordinates":polys}})
data=json.dumps({"type":"FeatureCollection","features":feats},separators=(",",":")).encode()
gzip.open(out,"wb",9).write(data)
print(len(feats), len(data), "->", len(gzip.compress(data,9)))
