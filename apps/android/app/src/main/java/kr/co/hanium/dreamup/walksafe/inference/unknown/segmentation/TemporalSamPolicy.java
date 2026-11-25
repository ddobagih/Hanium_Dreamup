package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;
import java.util.*;
/** Experimental display-only grouping of unprompted SAM silhouettes. No detector or GT input.
 * A repeatable slanted slender component can start an anonymous track, not a class prediction.
 * Only its short list of geometrically supported members is claimed; no bbox containment merge. */
final class TemporalSamPolicy {
 public record Part(float l,float t,float r,float b,float area,float cx,float cy,float varX,float varY,float covXY){}
 public record Group(int id,float l,float t,float r,float b,List<Integer> members,boolean predicted){}
 private record Box(double l,double t,double r,double b) {
  double w(){return r-l;}double h(){return b-t;}double x(){return (r+l)/2;}double y(){return (b+t)/2;}
  Box plus(Box q){return new Box(Math.min(l,q.l),Math.min(t,q.t),Math.max(r,q.r),Math.max(b,q.b));}
  Box clip(int w,int h){return new Box(limit(l,0,w),limit(t,0,h),limit(r,0,w),limit(b,0,h));}
 }
 private record Rod(int j,Box box,double angle,double slender,double len,double bx,double by,double tx,double ty){}
 private record Obs(Rod rod,Box body,int foot,List<Integer> assembly){}
 private static class Track{
  int id,hits;boolean confirmed; double angle,seen,shaftTime,dx,dy,scale,rodLen,lastRodX,lastRodY;
  Box box; boolean whole,dense; double endX,endY,shaftBoxH; Track(int id){this.id=id;}
  Box forecast(double tm,int w,int h){
   double dt=limit(tm-seen,0,.5),sc=Math.exp(limit(scale*dt,-.28,.36));
   double x=box.x()+dx*dt,y=box.y()+dy*dt;
   return new Box(x-box.w()*sc*.5,y-box.h()*sc*.5,x+box.w()*sc*.5,y+box.h()*sc*.5).clip(w,h);
  }
 }
 private int width,height,next=1;private double clock=Double.NaN;private final ArrayList<Track> tracks=new ArrayList<>();
 private List<Part> previous=Collections.emptyList();
 private record Shift(double x,double y){}
 // Common motion of independently matched silhouettes compensates for hand-held camera bob.
 // This evidence moves the search window only; it never creates a track or claims a mask.
 private static Shift motion(List<Part> old,List<Part> cur,int w,int h) {
  List<Shift> moves=new ArrayList<>();Set<Integer> taken=new HashSet<>();
  for(Part a:old){Box x=bounds(a);if(a.area<55||area(x)>.22*w*h)continue;
   double best=1.0,runner=2;int idx=-1;
   for(int j=0;j<cur.size();j++){Part b=cur.get(j);Box y=bounds(b);if(b.area<=0||y.h()<=0||y.w()<=0)continue;
    double dx=(b.cx-a.cx)/w,dy=(b.cy-a.cy)/h;if(Math.abs(dx)>.12||Math.abs(dy)>.19)continue;
    double err=.68*Math.abs(Math.log(y.w()/Math.max(1,x.w())))+.68*Math.abs(Math.log(y.h()/Math.max(1,x.h())))
       +.50*Math.abs(Math.log(b.area/a.area))+1.4*Math.hypot(dx,dy);
    if(err<best){runner=best;best=err;idx=j;}else runner=Math.min(runner,err);
   }
   if(idx>=0&&best<.69&&runner-best>.10&&taken.add(idx)){Part b=cur.get(idx);moves.add(new Shift(b.cx-a.cx,b.cy-a.cy));}
  }
  Shift winner=null;int count=0;
  for(Shift v:moves){int n=0;double dx=0,dy=0;for(Shift q:moves)if(Math.abs(v.x-q.x)<.021*w&&Math.abs(v.y-q.y)<.032*h){n++;dx+=q.x;dy+=q.y;}
   if(n>count){count=n;winner=new Shift(dx/n,dy/n);}}
  return count>=3&&2*count>=moves.size()?winner:new Shift(0,0);
 }
 private static Box bounds(Part p){return new Box(p.l,p.t,p.r,p.b);}
 private static double limit(double x,double lo,double hi){return Math.max(lo,Math.min(hi,x));}
 private static double area(Box a){return Math.max(0,a.w())*Math.max(0,a.h());}
 private static double inter(Box a,Box b){return Math.max(0,Math.min(a.r,b.r)-Math.max(a.l,b.l))*Math.max(0,Math.min(a.b,b.b)-Math.max(a.t,b.t));}
 private static double iou(Box a,Box b){double i=inter(a,b);return i/Math.max(1e-6,area(a)+area(b)-i);}
 private static double span(double a,double d,double lo,double hi){return Math.abs(d)<1e-7?1e9:Math.max(0,((d>0?hi:lo)-a)/d);}
 private static Box centered(double x,double y,double w,double h){return new Box(x-w/2,y-h/2,x+w/2,y+h/2);}
 private static Rod rod(Part p,int j,int w,int h){
  Box b=bounds(p); if(area(b)<=0||p.area<18||b.h()<.055*h||b.w()<.017*w||b.b<.44*h||b.h()>.76*h||b.w()>.66*w)return null;
  double z=Math.hypot(p.varX-p.varY,2*p.covXY),sum=p.varX+p.varY,rad=.5*Math.atan2(2*p.covXY,p.varX-p.varY);
  double ux=Math.cos(rad),uy=Math.sin(rad); if(uy<0){ux=-ux;uy=-uy;}
  double e=Math.sqrt(Math.max(0,sum+z)/Math.max(.25,sum-z)),fill=p.area/area(b);
  // Vertical stems are ambiguous with trunks and poles in a single RGB view.
  if(e<4||uy<.39||uy>.935||fill<.044||fill>.59)return null;
  double m=1.78*Math.sqrt((sum+z)/2);
  double down=Math.min(m,Math.min(span(p.cx,ux,b.l,b.r),span(p.cy,uy,b.t,b.b)));
  double up=Math.min(m,Math.min(span(p.cx,-ux,b.l,b.r),span(p.cy,-uy,b.t,b.b)));
  return new Rod(j,b,Math.atan2(uy,ux),e,down+up,p.cx+down*ux,p.cy+down*uy,p.cx-up*ux,p.cy-up*uy);
 }
 private static List<Obs> observations(List<Part> ps,int w,int h){
  List<Obs> out=new ArrayList<>();ArrayList<Rod> rods=new ArrayList<>();
  for(int i=0;i<ps.size();i++){Rod r=rod(ps.get(i),i,w,h);if(r!=null)rods.add(r);}
  rods.sort(Comparator.comparingDouble((Rod a)->a.len).reversed());
  for(Rod r:rods){
   boolean nested=false;for(Obs o:out)if(Math.abs(o.rod.angle-r.angle)<.24&&inter(o.rod.box,r.box)>.72*area(r.box)){nested=true;break;}
   if(nested)continue;
   int foot=-1;double best=1e3,runner=1e3;Box bb=r.box;Box bestBox=null;
   for(int j=0;j<ps.size();j++){if(j==r.j)continue;Part p=ps.get(j);Box q=bounds(p);
    double fill=p.area/Math.max(1,area(q));if(fill<.30||q.w()<.065*r.len||q.w()>.86*r.len||q.h()<.10*r.len||q.h()>1.25*r.len)continue;
    if(q.t<r.ty+.30*(r.by-r.ty)||q.b<r.by+.08*r.len||q.b>r.by+1.15*r.len)continue;
    if(q.h()>2.8*q.w()&&fill<.60)continue; // thin upright/branch can sit right next to the handlebars
    double dx=Math.max(0,Math.max(q.l-r.bx,r.bx-q.r)),dy=Math.max(0,Math.max(q.t-r.by,r.by-q.b));
    double d=Math.hypot(dx,dy)/r.len;if(d>.17||Math.abs(q.x()-r.bx)>.54*r.len)continue;
    // A compact base near two different rods is not ownership evidence.
    boolean shared=false;for(Rod other:rods){if(other==r||inter(r.box,other.box)>.60*Math.min(area(r.box),area(other.box)))continue;
     if(Math.hypot(other.bx-r.bx,other.by-r.by)<.34*Math.min(r.len,other.len)){shared=true;break;}}
    if(shared)continue;
    double val=d+.20*Math.abs(q.x()-r.bx)/r.len-.09*Math.min(1,q.h()/r.len);
    if(val<best){if(bestBox!=null&&iou(q,bestBox)<.36&&inter(q,bestBox)<.80*Math.min(area(q),area(bestBox)))runner=best;best=val;foot=j;bestBox=q;}
    else if(bestBox!=null&&iou(q,bestBox)<.36&&inter(q,bestBox)<.80*Math.min(area(q),area(bestBox)))runner=Math.min(runner,val);
   }
   if(foot>=0&&runner-best<.035)foot=-1;
   if(foot>=0)bb=bb.plus(bounds(ps.get(foot)));
   // Bounded display margin for ends lost by thin masks. Not used to claim any enclosed pixels.
   double mx=bb.w()*(foot>=0?.055:.25),top=bb.h()*(foot>=0?.065:.38),bot=bb.h()*(foot>=0?.05:.50);
   bb=new Box(bb.l-mx,bb.t-top,bb.r+mx,bb.b+bot).clip(w,h);
   out.add(new Obs(r,bb,foot,Collections.emptyList()));
  }
  // An upright stem alone is too ambiguous; two separate axle supports and a deck
  // allow an alternate seed. A complete assembly cannot donate its parts to a second seed.
  List<DenseSamSeeds.Support> assemblies=DenseSamSeeds.proposals(ps,w,h);
  for(DenseSamSeeds.Support s:assemblies){
   List<Integer> ids=Arrays.asList(s.stem(),s.deck(),s.leftWheel(),s.rightWheel());
   Part stem=ps.get(s.stem());Box sb=bounds(stem);double an=.5*Math.atan2(2*stem.covXY,stem.varX-stem.varY);
   if(an<0)an+=Math.PI;double len=Math.hypot(sb.w(),sb.h());
   Rod axis=new Rod(s.stem(),sb,an,5,len,sb.x(),sb.b,sb.x(),sb.t);
   Box body=new Box(s.l(),s.t(),s.r(),s.b());
   out.removeIf(o->o.assembly.isEmpty()&&(ids.contains(o.rod.j)||ids.contains(o.foot)));
   out.add(0,new Obs(axis,body,-1,ids));
  }
  return out;
 }
 private static double cost(Track a,Box f,Obs o,double tm){
  if(a.dense!=!o.assembly.isEmpty())return 9;
  double scaleSinceShaft=limit(f.h()/Math.max(1,a.shaftBoxH),.67,2.3);
  double ang=Math.abs(a.angle-o.rod.angle),ratio=o.rod.len/Math.max(1,a.rodLen*scaleSinceShaft);
  if(ang>.48||ratio<.46||ratio>2.3)return 9;
  // Do not give a close track to a neighbor's sapling when the scooter grows towards camera.
  if(a.confirmed&&ratio<.73&&ang>.20)return 9;
  double dx=(o.body.x()-f.x())/Math.max(18,f.w()),dy=(o.body.y()-f.y())/Math.max(18,f.h());
  double dist=Math.hypot(dx,dy);double ov=iou(f,o.body);if(dist>.95||ov<.085)return 9;
  return dist+.31*(1-ov)+.28*ang+.19*Math.abs(Math.log(ratio));
 }
 private void observe(Track tr,Box b,double tm,int w,int h){
  if(tr.box!=null){double dt=tm-tr.seen;double cx=(b.x()-tr.box.x())/dt,cy=(b.y()-tr.box.y())/dt;
   tr.dx=.55*tr.dx+.45*limit(cx,-w,w);tr.dy=.55*tr.dy+.45*limit(cy,-h,h);
   double ratio=Math.sqrt(area(b)/Math.max(1,area(tr.box)));tr.scale=.55*tr.scale+.45*limit(Math.log(Math.max(.01,ratio))/dt,-1.05,1.05);}
  tr.box=b;tr.seen=tm;
 }
 private Group emit(Track tr,Box b,List<Integer> ids,boolean predicted){return new Group(tr.id,(float)b.l,(float)b.t,(float)b.r,(float)b.b,ids,predicted);}
 List<Group> update(double tm,int w,int h,List<Part> ps){
  if(!Double.isFinite(tm)||w<=0||h<=0){tracks.clear();previous=Collections.emptyList();clock=Double.NaN;return Collections.emptyList();}
  if(!Double.isFinite(clock)||tm<=clock||tm-clock>1||w!=width||h!=height){tracks.clear();previous=Collections.emptyList();next=1;}
  Shift cam=motion(previous,ps,w,h);previous=new ArrayList<>(ps);
  for(Track a:tracks){Box b=a.box;a.box=new Box(b.l+cam.x,b.t+cam.y,b.r+cam.x,b.b+cam.y);}
  width=w;height=h;clock=tm;
  tracks.removeIf(a->tm-a.seen>.65+1e-5);
  List<Obs> obs=observations(ps,w,h);List<Group> groups=new ArrayList<>();Set<Integer> used=new HashSet<>(),claimed=new HashSet<>();
  boolean[] busy=new boolean[obs.size()];boolean[] collided=new boolean[tracks.size()];
  record Pair(int i,int j,double value){}
  List<Pair> pairs=new ArrayList<>();
  for(int i=0;i<tracks.size();i++){Track a=tracks.get(i);Box f=a.forecast(tm,w,h);double b1=9,b2=9;
   for(int j=0;j<obs.size();j++){double c=cost(a,f,obs.get(j),tm);if(c>=1.10)continue;pairs.add(new Pair(i,j,c));
    if(c<b1){b2=b1;b1=c;}else if(c<b2)b2=c;}
   collided[i]=b2-b1<.105&&b2<1.10;
  }
  pairs.sort(Comparator.comparingDouble(Pair::value));int[] assignment=new int[tracks.size()];Arrays.fill(assignment,-1);
  for(Pair p:pairs){if(collided[p.i]||assignment[p.i]>=0||busy[p.j])continue;boolean ambiguous=false;
   for(Pair q:pairs){if(q.i!=p.i&&q.j==p.j&&Math.abs(q.value-p.value)<.12){ambiguous=true;break;}}
   if(ambiguous){collided[p.i]=true;continue;}assignment[p.i]=p.j;busy[p.j]=true;}
  for(int i=0;i<tracks.size();i++){Track a=tracks.get(i);Box f=a.forecast(tm,w,h);int j=assignment[i];
   if(j>=0){
    Obs o=obs.get(j);Box b=o.body;
    if(used.contains(o.rod.j)||(!o.assembly.isEmpty()&&!Collections.disjoint(used,o.assembly))){collided[i]=true;continue;}
    observe(a,b,tm,w,h);a.hits++;a.confirmed|=a.hits>=2;a.angle=o.rod.angle;a.rodLen=o.rod.len;a.shaftTime=tm;a.whole=false;
    a.shaftBoxH=b.h();a.endX=(o.rod.bx-b.l)/Math.max(1,b.w());a.endY=(o.rod.by-b.t)/Math.max(1,b.h());
    if(a.confirmed){ArrayList<Integer> mem=new ArrayList<>();
     if(!o.assembly.isEmpty()){mem.addAll(o.assembly);used.addAll(mem);groups.add(emit(a,b,mem,false));continue;}
     mem.add(o.rod.j);used.add(o.rod.j);
     if(o.foot>=0&&used.add(o.foot))mem.add(o.foot);groups.add(emit(a,b,mem,false));}
   }
  }
  for(int i=0;i<tracks.size();i++){if(assignment[i]>=0||collided[i])continue;Track a=tracks.get(i);if(!a.confirmed)continue;
   Box f=a.forecast(tm,w,h);int idx=-1;double best=0,second=0;
   if(a.dense){ // Do not acquire an ambiguous wheels-only or shared parent mask in a crowded row.
    if(tm-a.seen<=.40+1e-5&&f.w()>1&&f.h()>1&&a.box.r<w-1&&a.box.b<h-1&&a.box.l>1)groups.add(emit(a,f,Collections.emptyList(),true));continue;
   }
   // A later whole mask may take over from fragmented evidence. Never choose a mask simply
   // because it contains the previous track: scale, centre and exclusivity must agree.
   for(int j=0;j<ps.size();j++){if(used.contains(j))continue;Part p=ps.get(j);Box q=bounds(p);double ratio=area(q)/Math.max(1,area(f)),fill=p.area/Math.max(1,area(q));
    boolean clipped=q.l<=2||q.r>=w-2||q.b>=h-2;
    if(ratio<(clipped?.26:.50)||ratio>2.8||q.h()<(clipped?.31:.65)*f.h()||q.w()<.60*f.w()||fill<.14||fill>.76)continue;
    if(q.h()>3.8*q.w()||rod(p,j,w,h)!=null)continue;
    // A parent SAM mask can already contain a separate sapling/adjacent stem. Do not
    // inherit such a mask as a whole scooter just because its outer rectangle is excellent.
    boolean embedded=false;
    for(int k=0;k<ps.size();k++){if(j==k)continue;Part z=ps.get(k);Box u=bounds(z);
     if(u.h()<.32*q.h()||u.w()>.32*q.w()||u.h()<1.80*u.w()||u.y()>q.t+.67*q.h()||Math.abs(u.x()-q.x())<.19*q.w()||inter(q,u)<.85*area(u))continue;
     double ang=.5*Math.atan2(2*z.covXY,z.varX-z.varY);if(ang<0)ang+=Math.PI;
     if(Math.abs(ang-a.angle)>.37){embedded=true;break;}
    }
    if(embedded)continue;
    boolean cross=false;for(Track other:tracks)if(other!=a&&other.confirmed&&iou(q,other.forecast(tm,w,h))>.20){cross=true;break;}
    if(cross)continue;
    double ov=iou(f,q);if(ov>best){second=best;best=ov;idx=j;}else second=Math.max(second,ov);
   }
   if(idx>=0&&best>=.33&&best-second>.065&&tm-a.shaftTime<=1.05){
    Box q=bounds(ps.get(idx));observe(a,q,tm,w,h);a.whole=true;used.add(idx);groups.add(emit(a,q,Collections.singletonList(idx),false));
   }else {
    // On approach the front wheel/fork can survive when the stem vanishes. Only a
    // compact, filled, uniquely located lower-end component may support an existing track.
    int leg=-1;double err=.68,alt=2;Box chosen=null;double ex=f.l+a.endX*f.w(),ey=f.t+a.endY*f.h();
    if(!a.whole&&a.hits>=3&&tm-a.shaftTime<=.66)for(int k=0;k<ps.size();k++){
     if(used.contains(k))continue;Part p=ps.get(k);Box q=bounds(p);double fill=p.area/Math.max(1,area(q));
     if(fill<.59||q.h()<.29*f.h()||q.h()>1.0*f.h()||q.w()<.10*f.w()||q.w()>.55*f.w()||q.h()<1.25*q.w()||q.h()>3.7*q.w())continue;
     double d=Math.hypot((q.x()-ex)/Math.max(1,f.w()),(q.t+.25*q.h()-ey)/Math.max(1,f.h()));
     boolean shared=false;for(Track other:tracks)if(other!=a&&inter(other.forecast(tm,w,h),q)>.42*area(q)){shared=true;break;}
     if(shared||d>.52)continue;if(d<err){alt=err;err=d;leg=k;chosen=q;}else alt=Math.min(alt,d);
    }
    if(leg>=0&&alt-err>.09){Box q=chosen;double bw=Math.max(f.w(),q.w()*3.5),bh=Math.max(f.h(),q.h()*1.94);
     Box b=new Box(q.x()-a.endX*bw,q.b-bh,q.x()+(1-a.endX)*bw,q.b).clip(w,h);
     observe(a,b,tm,w,h);used.add(leg);groups.add(emit(a,b,Collections.singletonList(leg),false));
    }else if(tm-a.seen<=.40+1e-5&&area(f)>20&&!(a.box.r>=w-1||a.box.l<=1||a.box.b>=h-1)){
     groups.add(emit(a,f,Collections.emptyList(),true));
    }
   }
  }
  for(int j=0;j<obs.size();j++){if(busy[j])continue;Obs o=obs.get(j);
   boolean close=false;for(Track a:tracks)if(iou(a.forecast(tm,w,h),o.body)>.24){close=true;break;}
   if(close||tracks.size()>=16)continue;
   // First sighting is tentative. Confirm after a second compatible observation.
   Track a=new Track(next++);a.angle=o.rod.angle;a.dense=!o.assembly.isEmpty();a.rodLen=o.rod.len;a.shaftBoxH=o.body.h();a.hits=1;a.shaftTime=tm;observe(a,o.body,tm,w,h);tracks.add(a);
  }
  return groups;
 }
}
