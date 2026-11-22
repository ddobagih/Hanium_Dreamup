package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory;

import java.util.*;


/** Android port of v7.1 with conservative coherent-mask preservation, RGB DISPLAY evidence only.
 * No upper image-area exclusion. No class names, image IDs, depth guesses or
 * previous-frame boxes enter grouping. Coherent SAM evidence overlapping YOLO
 * is retained with source links, not treated as another confirmed object/class.
 */
public final class EvidenceSamFusion {
 public static final String VERSION="open_ground_envelope_v10";
 public record Box(int l,int t,int r,int b){
  double w(){return r-l;}double h(){return b-t;}double area(){return Math.max(0,w())*Math.max(0,h());}
  Box plus(Box q){return new Box(Math.min(l,q.l),Math.min(t,q.t),Math.max(r,q.r),Math.max(b,q.b));}
 }
 public record Run(int y,int l,int r){}
 public record Known(double l,double t,double r,double b){}
 public static final class Mask {
  final int w,h,area;final double score;final BitSet bits;final long[] words;final Box box;final List<Run> runs;
  public Mask(int w,int h,double score,List<Run> runs){this.w=w;this.h=h;this.score=score;this.runs=immutable(runs);bits=new BitSet(w*h);
   for(Run r:runs){if(r.y<0||r.y>=h||r.l<0||r.r>w||r.l>=r.r)throw new IllegalArgumentException("mask run outside image");bits.set(r.y*w+r.l,r.y*w+r.r);}
   area=bits.cardinality();box=bounds(bits,w,h);words=bits.toLongArray();
  }
 }
 public record Candidate(int seed,Box box,List<Integer> members,String kind,int supportCount,double coverage,List<Integer> matchedYolo,List<Integer> contactParts){
 }
 private static final class G {
  int seed,support;Box box;String kind;double coverage,rank;BitSet mask;List<Integer> members=new ArrayList<>(),matched=new ArrayList<>(),contacts=new ArrayList<>();
  G(int s,Box b,String k){seed=s;box=b;kind=k;members.add(s);}
  Candidate freeze(){return new Candidate(seed,box,immutable(members),kind,support,coverage,immutable(matched),immutable(contacts));}
 }
 static final class Ctx {
  final int w,h;final List<Mask> ms;final List<Known> named;final int[][] intersections;
  Ctx(int w,int h,List<Mask> ms,List<Known> named){this.w=w;this.h=h;this.ms=ms;this.named=named;intersections=new int[ms.size()][ms.size()];for(int[] a:intersections)Arrays.fill(a,-1);}
  int overlap(int i,int j){if(i==j)return ms.get(i).area;if(intersections[i][j]>=0)return intersections[i][j];long[] a=ms.get(i).words,b=ms.get(j).words;int n=0;
   for(int k=0;k<Math.min(a.length,b.length);k++)n+=Long.bitCount(a[k]&b[k]);intersections[i][j]=intersections[j][i]=n;return n;}
 }
 private record Desc(BitSet mask,Box box,double fill,double top,double mid,double bot){}
 private static Box bounds(BitSet a,int w,int h){int l=w,t=h,r=0,b=0;
  for(int y=0;y<h;y++){int first=a.nextSetBit(y*w);if(first<0||first>=(y+1)*w)continue;int last=a.previousSetBit((y+1)*w-1);l=Math.min(l,first-y*w);r=Math.max(r,last-y*w+1);t=Math.min(t,y);b=y+1;}
  return a.isEmpty()?new Box(0,0,0,0):new Box(l,t,r,b);}
 private static int overlap(BitSet a,BitSet b){BitSet q=(BitSet)a.clone();q.and(b);return q.cardinality();}
 private static double inter(Box a,Box b){return Math.max(0,Math.min(a.r,b.r)-Math.max(a.l,b.l))*(double)Math.max(0,Math.min(a.b,b.b)-Math.max(a.t,b.t));}
 private static double iou(Box a,Box b){double i=inter(a,b);return i/Math.max(1,a.area()+b.area()-i);}
 private static double iou(Box a,Known b){double i=Math.max(0,Math.min(a.r,b.r)-Math.max(a.l,b.l))*Math.max(0,Math.min(a.b,b.b)-Math.max(a.t,b.t));return i/Math.max(1,a.area()+Math.max(0,b.r-b.l)*Math.max(0,b.b-b.t)-i);}
 private static double median(double[] values){if(values.length==0)return Double.NaN;double[] a=values.clone();Arrays.sort(a);return (a[(a.length-1)/2]+a[a.length/2])/2;}
 private static double band(double[] a,double lo,double hi){int l=(int)(a.length*lo),r=Math.max(l+1,(int)(a.length*hi));return median(Arrays.copyOfRange(a,l,r));}
 private static int root(int[] parent,int i){while(parent[i]!=i){parent[i]=parent[parent[i]];i=parent[i];}return i;}
 private static BitSet largest(Mask m){int n=m.runs.size();if(n==0)return m.bits;int[] parent=new int[n];for(int i=0;i<n;i++)parent[i]=i;
  List<Integer> prev=Collections.emptyList(),curr=new ArrayList<>();int last=-2;
  for(int i=0;i<n;i++){Run a=m.runs.get(i);if(a.y!=last){prev=a.y==last+1?curr:Collections.emptyList();curr=new ArrayList<>();last=a.y;}
   for(int j:prev){Run q=m.runs.get(j);if(a.l<=q.r&&a.r>=q.l)parent[root(parent,i)]=root(parent,j);}curr.add(i);}
  Map<Integer,Integer> counts=new LinkedHashMap<>();for(int i=0;i<n;i++)counts.merge(root(parent,i),m.runs.get(i).r-m.runs.get(i).l,Integer::sum);
  int winner=-1,max=-1;for(var e:counts.entrySet())if(e.getValue()>max){winner=e.getKey();max=e.getValue();}
  BitSet out=new BitSet(m.w*m.h);for(int i=0;i<n;i++)if(root(parent,i)==winner){Run r=m.runs.get(i);out.set(r.y*m.w+r.l,r.y*m.w+r.r);}return out;
 }
 private static Desc describe(BitSet input,int w,int h){int[] counts=new int[h];int max=0;
  for(int y=0;y<h;y++){counts[y]=input.get(y*w,(y+1)*w).cardinality();max=Math.max(max,counts[y]);}
  int top=-1,bot=0;for(int y=0;y<h;y++)if(counts[y]>=Math.max(3,max*.15)){if(top<0)top=y;bot=y+1;}if(top<0)return null;
  BitSet a=(BitSet)input.clone();a.clear(0,top*w);a.clear(bot*w,Math.max(bot*w,a.length()));Box b=bounds(a,w,h);double[] spans=new double[b.b-b.t];
  for(int y=b.t;y<b.b;y++){int f=a.nextSetBit(y*w);if(f>=0&&f<(y+1)*w)spans[y-b.t]=a.previousSetBit((y+1)*w-1)-f+1;}
  return new Desc(a,b,a.cardinality()/Math.max(1,b.area()),band(spans,.1,.3),band(spans,.35,.65),band(spans,.75,.95));
 }
 private static List<G> shapes(Ctx c){List<G> seeds=new ArrayList<>();
  for(int i=0;i<c.ms.size();i++){Mask m=c.ms.get(i);if(m.score<.45)continue;Desc d=describe(largest(m),c.w,c.h);if(d==null)continue;Box b=d.box;double w=b.w(),h=b.h(),fill=d.fill,top=d.top,mid=d.mid,bot=d.bot;
   if(h<.16*c.h||w<.018*c.w||fill<.12||fill>.92)continue;
   boolean taper=.18<w/h&&w/h<.95&&.25<fill&&fill<.85&&bot>1.5*top&&mid>1.12*top&&bot>1.15*mid;
   boolean articulated=.13<w/h&&w/h<1.2&&fill<.5&&mid<.45*Math.max(top,bot)&&bot>.20*h;
   boolean post=.06<w/h&&w/h<.42&&fill>.50&&Math.max(top,Math.max(mid,bot))/Math.max(1,Math.min(top,Math.min(mid,bot)))<1.65&&b.b>.5*c.h&&b.t>.05*c.h;
   double holes=0;
   if(.55<w/h&&w/h<1.7&&.30<fill&&fill<.80&&top>.65*w&&mid>.65*w){int start=b.t+(int)(h*.12),end=b.t+(int)(h*.65);
    for(int y=start;y<end;y++){int gaps=0,prev=-1;for(int bit=d.mask.nextSetBit(y*c.w+b.l);bit>=0&&bit<y*c.w+b.r;bit=d.mask.nextSetBit(bit+1)){if(prev>=0&&bit-prev>Math.max(3,w*.008))gaps++;prev=bit;}if(gaps>=3)holes++;}holes/=Math.max(1,end-start);}
   boolean panel=holes>.30||(.65<w/h&&w/h<1.5&&.55<fill&&fill<.82&&top>.75*w&&mid>.75*w&&bot<.60*top);
   boolean compact=.50<w/h&&w/h<.95&&.78<fill&&fill<.92&&Math.max(top,Math.max(mid,bot))/Math.max(1,Math.min(top,Math.min(mid,bot)))<1.35&&b.b>.5*c.h;
   if(!(taper||articulated||post||panel||compact))continue;
   G g=new G(i,b,taper?"taper":articulated?"assembly":post?"post":panel?"panel":"compact");g.mask=d.mask;seeds.add(g);
  }
  seeds.sort(Comparator.<G>comparingInt(g->g.mask.cardinality()).reversed().thenComparing(Comparator.comparingDouble((G g)->c.ms.get(g.seed).score).reversed()));
  List<G> kept=new ArrayList<>();for(G g:seeds){boolean duplicate=false;for(G q:kept)if(overlap(g.mask,q.mask)/(double)Math.max(1,Math.min(g.mask.cardinality(),q.mask.cardinality()))>.7){duplicate=true;break;}if(!duplicate)kept.add(g);}
  Set<Integer> seedIds=new HashSet<>();for(G g:kept)seedIds.add(g.seed);
  for(int j=0;j<c.ms.size();j++){Mask m=c.ms.get(j);if(seedIds.contains(j)||m.area<12)continue;double best=-1,second=-1;int idx=-1;
   for(int k=0;k<kept.size();k++){double f=overlap(m.bits,kept.get(k).mask)/(double)m.area;if(f>=best){second=best;best=f;idx=k;}else second=Math.max(second,f);}
   if(best>=.8&&(kept.size()==1||best-second>.15))kept.get(idx).members.add(j);}
  return kept;
 }
 private static G oriented(Ctx c,int i){Mask m=c.ms.get(i);Box box=m.box;
  if(m.score<.7||box.area()/(c.w*(double)c.h)<=.002||Math.max(box.w(),box.h())<.18*c.h)return null;
  BitSet a=largest(m);int n=a.cardinality();if(n<40)return null;double sx=0,sy=0;for(int bit=a.nextSetBit(0);bit>=0;bit=a.nextSetBit(bit+1)){sx+=bit%c.w;sy+=bit/c.w;}sx/=n;sy/=n;
  double vx=0,vy=0,cov=0;for(int bit=a.nextSetBit(0);bit>=0;bit=a.nextSetBit(bit+1)){double x=bit%c.w-sx,y=bit/c.w-sy;vx+=x*x;vy+=y*y;cov+=x*y;}vx/=n;vy/=n;cov/=n;
  double z=Math.hypot(vx-vy,2*cov),hi=(vx+vy+z)/2,lo=(vx+vy-z)/2;if(hi/Math.max(.25,lo)<3.5)return null;
  double angle=.5*Math.atan2(2*cov,vx-vy),ux=Math.cos(angle),uy=Math.sin(angle),min=Double.POSITIVE_INFINITY,max=-min;
  for(int bit=a.nextSetBit(0);bit>=0;bit=a.nextSetBit(bit+1)){double t=ux*(bit%c.w-sx)+uy*(bit/c.w-sy);min=Math.min(min,t);max=Math.max(max,t);}
  double step=(max-min+.001)/10;double[] low=new double[10],high=new double[10];int[] count=new int[10];Arrays.fill(low,Double.POSITIVE_INFINITY);Arrays.fill(high,Double.NEGATIVE_INFINITY);
  for(int bit=a.nextSetBit(0);bit>=0;bit=a.nextSetBit(bit+1)){double x=bit%c.w-sx,y=bit/c.w-sy,t=ux*x+uy*y,q=-uy*x+ux*y;int k=Math.min(9,(int)((t-min)/step));low[k]=Math.min(low[k],q);high[k]=Math.max(high[k],q);count[k]++;}
  double[] widths=new double[10];for(int k=0;k<10;k++)widths[k]=count[k]>2?high[k]-low[k]:0;
  double left=median(Arrays.copyOfRange(widths,0,3)),right=median(Arrays.copyOfRange(widths,7,10)),small=Math.min(left,right),large=Math.max(left,right);if(small<=1||large/small<1.8)return null;
  double mean=Arrays.stream(widths).average().orElse(0),variance=0,corr=0;for(int k=0;k<10;k++){variance+=(widths[k]-mean)*(widths[k]-mean);corr+=(k-4.5)*(widths[k]-mean);}if(Math.sqrt(variance/10)<1||Math.abs(corr/Math.sqrt(82.5*variance))<.65)return null;
  Box b=bounds(a,c.w,c.h);if(b.l<=1||b.t<=1||b.r>=c.w-1||b.b>=c.h-1)return null;return new G(i,b,"oriented_taper");
 }
 private static List<G> prior(Ctx c){List<G> out=shapes(c);
  for(int i=0;i<c.ms.size();i++){G g=oriented(c,i);if(g==null)continue;boolean dup=false;for(G q:out)if(iou(g.box,q.box)>.5||inter(g.box,q.box)/Math.max(1,g.box.area())>.8){dup=true;break;}if(!dup)out.add(g);}
  for(int i=0;i<c.ms.size();i++){Mask m=c.ms.get(i);Box b=m.box;double w=b.w(),h=b.h(),fill=m.area/Math.max(1,b.area());
   if(!(m.score>=.25&&m.score<.55&&h>=.24*c.h&&.18<w/h&&w/h<1.2&&.07<fill&&fill<.58&&b.b>.5*c.h))continue;
   double[] counts=new double[b.b-b.t];for(int y=b.t;y<b.b;y++)counts[y-b.t]=m.bits.get(y*c.w+b.l,y*c.w+b.r).cardinality();int n=counts.length;
   double upper=Arrays.stream(Arrays.copyOfRange(counts,0,Math.max(1,n/3))).max().orElse(0),middle=median(Arrays.copyOfRange(counts,n/3,2*n/3)),lower=Arrays.stream(Arrays.copyOfRange(counts,2*n/3,n)).max().orElse(0);
   if(upper<3||lower<.25*w||middle>.55*lower)continue;List<Integer> supports=new ArrayList<>();
   for(int j=0;j<c.ms.size();j++){Mask q=c.ms.get(j);if(j==i||q.score<.5||q.area>m.area*.9)continue;if(c.overlap(i,j)/(double)Math.max(1,q.area)<.8)continue;boolean dup=false;for(int k:supports)if(iou(q.box,c.ms.get(k).box)>=.6){dup=true;break;}if(!dup)supports.add(j);}
   if(supports.size()>=2){G g=new G(i,b,"supported_whole");g.members.addAll(supports);out.removeIf(q->inter(b,q.box)/Math.max(1,q.box.area())>.70);boolean dup=false;for(G q:out)if(iou(b,q.box)>.5){dup=true;break;}if(!dup)out.add(g);}
  }
  List<G> partial=new ArrayList<>();for(int i=0;i<c.ms.size();i++){Mask m=c.ms.get(i);Box b=m.box;double w=b.w(),h=b.h(),fill=m.area/Math.max(1,b.area());
   if(m.score<.6||h<.1*c.h||!(.15<w/Math.max(1,h)&&w/Math.max(1,h)<2.6)||!(.2<fill&&fill<.94)||b.area()/(c.w*(double)c.h)<=.002||b.b<.45*c.h)continue;
   if((b.l<=1?1:0)+(b.t<=1?1:0)+(b.r>=c.w-1?1:0)+(b.b>=c.h-1?1:0)>=2)continue;boolean dup=false;
   for(G q:out)if(inter(b,q.box)/Math.max(1,b.area())>.65||iou(b,q.box)>.35){dup=true;break;}if(!dup)partial.add(new G(i,b,"partial"));}
  partial.sort(Comparator.comparingDouble((G g)->c.ms.get(g.seed).score).reversed());for(G g:partial){boolean dup=false;for(G q:out)if(iou(g.box,q.box)>=.35){dup=true;break;}if(!dup)out.add(g);}return out;
 }
 private static List<G> parents(Ctx c){List<G> result=new ArrayList<>();
  for(int i=0;i<c.ms.size();i++){Mask m=c.ms.get(i);Box b=m.box;double A=m.area,ba=b.area();if(m.score<.30||ba/(c.w*(double)c.h)<=.003||A<.1*ba)continue;
   List<Integer> supports=new ArrayList<>();for(int j=0;j<c.ms.size();j++){Mask q=c.ms.get(j);if(j!=i&&q.score>=.35&&.015*A<q.area&&q.area<.70*A&&c.overlap(i,j)/(double)Math.max(1,q.area)>=.75)supports.add(j);}
   supports.sort(Comparator.<Integer>comparingDouble(j->c.ms.get(j).score).reversed().thenComparing(Comparator.reverseOrder()));List<Integer> diverse=new ArrayList<>();BitSet covered=new BitSet(c.w*c.h);
   for(int j:supports){boolean dup=false;for(int k:diverse)if(c.overlap(j,k)/(double)Math.max(1,Math.min(c.ms.get(j).area,c.ms.get(k).area))>.5){dup=true;break;}if(!dup){diverse.add(j);BitSet q=(BitSet)c.ms.get(j).bits.clone();q.and(m.bits);covered.or(q);}}
   double coverage=covered.cardinality()/Math.max(1,A);boolean weak=diverse.size()==1&&coverage>=.18&&m.score>=.35&&A/Math.max(1,ba)<.55;
   if(!weak&&(diverse.size()<2||coverage<.12))continue;if(covered.isEmpty())continue;Box envelope=bounds(covered,c.w,c.h);
   if(Math.max(envelope.w()/Math.max(1,b.w()),envelope.h()/Math.max(1,b.h()))<.5||envelope.area()/Math.max(1,ba)<(weak?.05:.10))continue;
   int rectangular=0;for(int j:diverse){Mask q=c.ms.get(j);if(q.area/Math.max(1,q.box.area())>.80)rectangular++;}
   if(b.w()/Math.max(1,b.h())>4||(A/Math.max(1,ba)>.8&&rectangular/(double)diverse.size()>.8))continue;
   G g=new G(i,b,weak?"large_plus_one":"large_plus_parts");g.members.addAll(diverse);g.support=diverse.size();g.coverage=coverage;g.rank=m.score+.30*coverage+.03*Math.min(5,diverse.size());result.add(g);
  }
  result.sort(Comparator.comparingDouble((G g)->g.rank).reversed());List<G> kept=new ArrayList<>();
  for(G g:result){boolean dup=false;for(G q:kept)if(iou(g.box,q.box)>.55||inter(g.box,q.box)/Math.max(1,Math.min(g.box.area(),q.box.area()))>.85){dup=true;break;}if(!dup)kept.add(g);}return kept;
 }
 private record Contact(double strength,int owner,int part,int pixels){}
 private static BitSet dilate(Mask m,int radius){BitSet a=new BitSet(m.w*m.h);for(Run r:m.runs)for(int y=Math.max(0,r.y-radius);y<Math.min(m.h,r.y+radius+1);y++)a.set(y*m.w+Math.max(0,r.l-radius),y*m.w+Math.min(m.w,r.r+radius));return a;}
 /** A closed, coherent silhouette is evidence independently of image position.
  * This is not class recognition. In particular, rectangular tile/key fragments
  * are not rescued merely because the SAM score is high. No maximum area gate.
  */
 private static boolean coherent(Ctx c,int i){
  Mask m=c.ms.get(i);Box b=m.box;double w=b.w(),h=b.h(),fill=m.area/Math.max(1,b.area());
  if(m.score<.70||h<.16*c.h||w<.025*c.w||w/Math.max(1,h)<.25||w/Math.max(1,h)>1.8||fill<.60||fill>.93)return false;
  if(b.l>1&&b.r<c.w-1&&(fill<.75||w/h>1.25))return false;
  BitSet component=largest(m);if(component.cardinality()<.90*m.area)return false;
  double[] widths=new double[(int)h];int spanArea=0;
  for(int y=b.t;y<b.b;y++){int first=component.nextSetBit(y*c.w+b.l);if(first<0||first>=y*c.w+b.r)continue;int width=component.previousSetBit(y*c.w+b.r-1)-first+1;widths[y-b.t]=width;spanArea+=width;}
  if(component.cardinality()<.92*spanArea)return false;
  double middle=band(widths,.25,.70),top=band(widths,0,.15),bottom=band(widths,.85,1);
  // A straight-sided perspective polygon is not a closed object silhouette.
  // Require actual curved sides, rather than only a changing rectangle width.
  double leftCurved=0,rightCurved=0;int samples=0;
  int y0=b.t+(int)(h*.10),y1=b.t+(int)(h*.70);
  int f0=component.nextSetBit(y0*c.w),f1=component.nextSetBit(y1*c.w);
  if(f0<0||f1<0||f0>=(y0+1)*c.w||f1>=(y1+1)*c.w)return false;
  double l0=f0%c.w,l1=f1%c.w,r0=component.previousSetBit((y0+1)*c.w-1)%c.w,r1=component.previousSetBit((y1+1)*c.w-1)%c.w;
  for(int y=y0+1;y<y1;y++){int f=component.nextSetBit(y*c.w);if(f<0||f>=(y+1)*c.w)continue;double alpha=(y-y0)/(double)(y1-y0),l=l0+(l1-l0)*alpha,r=r0+(r1-r0)*alpha;
   leftCurved+=Math.max(0,l-f%c.w);rightCurved+=Math.max(0,component.previousSetBit((y+1)*c.w-1)%c.w-r);samples++;}
  if((leftCurved+rightCurved)/Math.max(1,samples)<.04*w)return false;
  if((b.l>1&&leftCurved/Math.max(1,samples)<.015*w)||(b.r<c.w-1&&rightCurved/Math.max(1,samples)<.015*w))return false;
  boolean topClosed=top<.93*middle,bottomClosed=bottom<.93*middle;
  // A clipped object need not invent the missing contour beyond the image.
  return (topClosed||b.t<=1)&&(bottomClosed||b.b>=c.h-1)&&(topClosed||bottomClosed);
 }
 private static boolean sceneContainer(Ctx c,int i,List<Integer> solids){
  Mask m=c.ms.get(i);if(m.area/Math.max(1,m.box.area())<.75)return false;
  int edges=(m.box.l<=1?1:0)+(m.box.t<=1?1:0)+(m.box.r>=c.w-1?1:0)+(m.box.b>=c.h-1?1:0);
  if(edges<2)return false; // never sufficient alone; closed children and unexplained pixels are also required
  List<Integer> children=new ArrayList<>();BitSet covered=new BitSet(c.w*c.h);
  for(int j:solids){Mask q=c.ms.get(j);if(j==i||q.area>.45*m.area||c.overlap(i,j)<.8*q.area)continue;
   boolean duplicate=false;for(int k:children)if(c.overlap(j,k)>.3*Math.min(q.area,c.ms.get(k).area)){duplicate=true;break;}
   if(!duplicate){children.add(j);covered.or(q.bits);}
  }
  // A broad region containing several independent closed silhouettes with mostly
  // unexplained pixels is a scene container, not proof of one assembled object.
  boolean onlyLowerParts=!children.isEmpty();for(int j:children)if(c.ms.get(j).box.t<m.box.t+.70*m.box.h())onlyLowerParts=false;
  return children.size()>=2&&!onlyLowerParts&&covered.cardinality()<.50*m.area;
 }
 /** RGB-only surface evidence, NOT measured planarity or semantic floor labels.
  * Actual edge continuation and independent occlusion cut-outs must agree.
  * There is no maximum mask/frame-area rule and no absolute image-position veto.
  */
 static boolean surfaceSeed(Ctx c,int i){
  Mask m=c.ms.get(i);Box b=m.box;double width=b.w(),height=b.h(),fill=m.area/Math.max(1,b.area());
  if(m.area<40||fill<.45||width/Math.max(1,height)<.55||coherent(c,i))return false;
  int margin=Math.max(1,(int)Math.rint(Math.max(c.w,c.h)/192.0));int left=0,right=0,top=0,bottom=0;
  double[] rows=new double[(int)height];
  for(int y=b.t;y<b.b;y++){int first=m.bits.nextSetBit(y*c.w);if(first<0||first>=(y+1)*c.w)continue;int last=m.bits.previousSetBit((y+1)*c.w-1);rows[y-b.t]=m.bits.get(y*c.w,(y+1)*c.w).cardinality();if(first%c.w<=margin)left++;if(last%c.w>=c.w-margin-1)right++;}
  for(int x=b.l;x<b.r;x++){
   boolean hasTop=false,hasBottom=false;for(int y=0;y<=margin;y++){hasTop|=m.bits.get(y*c.w+x);hasBottom|=m.bits.get((c.h-1-y)*c.w+x);}if(hasTop)top++;if(hasBottom)bottom++;
  }
  double le=left/Math.max(1,height),re=right/Math.max(1,height),te=top/Math.max(1,width),be=bottom/Math.max(1,width);
  int longEdges=(le>=.55?1:0)+(re>=.55?1:0)+(te>=.55?1:0)+(be>=.55?1:0);
  if(longEdges==0)return false;
  double upper=band(rows,0,.20),lower=band(rows,.80,1);double[] bands=new double[5];int nondecreasing=0;
  for(int k=0;k<5;k++){bands[k]=band(rows,k/5.,(k+1)/5.);if(k>0&&bands[k]>=.90*bands[k-1])nondecreasing++;}
  boolean expanding=be>=.55&&lower>=1.25*Math.max(1,upper)&&lower>.75*width&&nondecreasing>=3;
  boolean continued=fill>=.80&&longEdges>=2;
  if(!expanding&&!continued)return false;
  List<Integer> occluders=new ArrayList<>();
  for(int j=0;j<c.ms.size();j++){Mask q=c.ms.get(j);if(j==i||q.score<.55||q.box.h()<.12*c.h||q.area<.001*c.w*c.h||c.overlap(i,j)>.10*q.area)continue;
   int inRectangle=0;for(Run r:q.runs)if(r.y>=b.t&&r.y<b.b)inRectangle+=Math.max(0,Math.min(r.r,b.r)-Math.max(r.l,b.l));if(inRectangle<.25*q.area)continue;
   boolean duplicate=false;for(int k:occluders)if(c.overlap(j,k)>.30*Math.min(q.area,c.ms.get(k).area)){duplicate=true;break;}if(!duplicate)occluders.add(j);
  }
  return occluders.size()>=(continued?1:2);
 }
 private static boolean continuedEdge(Mask m){
  int margin=Math.max(1,(int)Math.rint(Math.max(m.w,m.h)/192.0)),left=0,right=0,top=0,bottom=0;Box b=m.box;
  for(int y=b.t;y<b.b;y++){int first=m.bits.nextSetBit(y*m.w);if(first<0||first>=(y+1)*m.w)continue;int last=m.bits.previousSetBit((y+1)*m.w-1);if(first%m.w<=margin)left++;if(last%m.w>=m.w-margin-1)right++;}
  for(int x=b.l;x<b.r;x++){boolean t=false,z=false;for(int y=0;y<=margin;y++){t|=m.bits.get(y*m.w+x);z|=m.bits.get((m.h-1-y)*m.w+x);}if(t)top++;if(z)bottom++;}
  return Math.max(left,right)>=.55*b.h()||Math.max(top,bottom)>=.55*b.w();
 }
 private static boolean strongClosedEvidence(Ctx c,int i,Set<Integer> protectedIds){
  Mask m=c.ms.get(i);Box b=m.box;return protectedIds.contains(i)&&(m.score>=.80||(b.l>1&&b.t>1&&b.r<c.w-1&&b.b<c.h-1));
 }
 private static Set<Integer> surfaces(Ctx c,Set<Integer> protectedIds){
  Set<Integer> seeds=new HashSet<>(),out=new HashSet<>();for(int i=0;i<c.ms.size();i++)if(surfaceSeed(c,i))seeds.add(i);out.addAll(seeds);
  // One hop only. A foreground part that is largely excluded from the plane
  // cannot become a surface merely because its rectangle overlaps that plane.
  for(int i=0;i<c.ms.size();i++){Mask m=c.ms.get(i);if(strongClosedEvidence(c,i,protectedIds)||m.area/Math.max(1,m.box.area())<.55||m.box.w()/Math.max(1,m.box.h())<.55||!continuedEdge(m))continue;
   for(int j:seeds)if(m.area<c.ms.get(j).area&&c.overlap(i,j)>.80*m.area){out.add(i);break;}}
  return out;
 }
 /** Empty walkways need not contain an occluding object. Admit only an OPEN
  * ground-envelope cue: actual pixels continue along BOTH image sides and the
  * bottom, while occupied row widths widen and then stay broad toward the foot.
  * This is a conservative 2D hypothesis, not measured ground or a maximum-area
  * veto. Solid curves, known detections and supported assemblies remain guarded.
  */
 static boolean openGroundSeed(Ctx c,int i){
  Mask m=c.ms.get(i);Box b=m.box;double width=b.w(),height=b.h();
  if(m.area<40||m.area/Math.max(1,b.area())<.50||coherent(c,i))return false;
  int margin=Math.min(Math.min(c.w,c.h)-1,2*Math.max(1,(int)Math.rint(Math.max(c.w,c.h)/192.0))+1);
  int left=0,right=0,bottom=0;double[] rows=new double[(int)height];
  for(int y=b.t;y<b.b;y++){int first=m.bits.nextSetBit(y*c.w);if(first<0||first>=(y+1)*c.w)continue;int last=m.bits.previousSetBit((y+1)*c.w-1);rows[y-b.t]=m.bits.get(y*c.w,(y+1)*c.w).cardinality();if(first%c.w<=margin)left++;if(last%c.w>=c.w-margin-1)right++;}
  for(int x=b.l;x<b.r;x++){boolean hit=false;for(int y=Math.max(0,c.h-margin-1);y<c.h;y++)hit|=m.bits.get(y*c.w+x);if(hit)bottom++;}
  if(left<.20*height||right<.20*height||bottom<.85*width)return false;
  double[] bands=new double[5];int nondecreasing=0;
  for(int k=0;k<5;k++){bands[k]=band(rows,k/5.,(k+1)/5.);if(k>0&&bands[k]>=.95*bands[k-1])nondecreasing++;}
  if(bands[0]>.65*bands[4]||bands[4]<.90*width||nondecreasing<3)return false;
  return bands[2]>.85*width&&bands[3]>.85*width;
 }
 public static List<Candidate> select(int w,int h,List<Mask> masks,List<Known> named){
  if(w<=0||h<=0)throw new IllegalArgumentException("image dimensions");Ctx c=new Ctx(w,h,masks,named);
  List<Integer> solids=new ArrayList<>();for(int i=0;i<masks.size();i++)if(coherent(c,i))solids.add(i);
  Set<Integer> containers=new HashSet<>();for(int i=0;i<masks.size();i++)if(sceneContainer(c,i,solids))containers.add(i);
  List<G> originalParents=parents(c),parents=new ArrayList<>(originalParents),old=prior(c);parents.removeIf(g->containers.contains(g.seed));old.removeIf(g->containers.contains(g.seed));
  // Preserve the exact foreground box; a surrounding envelope cannot erase it.
  solids.removeIf(i->{Mask m=masks.get(i);if(containers.contains(i))return true;
   // A clipped region has less closed-boundary evidence. Do not invent a new
   // object from a moderate-score edge patch; an existing shape seed may stay.
   double clippedThreshold=m.box.t>1&&m.box.b<h-1?.80:.85; // both closed caps remain visible for side-only clipping
   if((m.box.l<=1||m.box.t<=1||m.box.r>=w-1||m.box.b>=h-1)&&m.score<clippedThreshold){boolean previousSeed=false;for(G g:old)if(g.seed==i){previousSeed=true;break;}if(!previousSeed)return true;}
   for(Known b:named){double inside=Math.max(0,Math.min(m.box.r,b.r)-Math.max(m.box.l,b.l))*Math.max(0,Math.min(m.box.b,b.b)-Math.max(m.box.t,b.t));if(inside>.85*m.box.area())return true;}
   for(G g:originalParents){Mask parent=masks.get(g.seed);if(g.seed!=i&&!containers.contains(g.seed)&&m.area<.8*parent.area&&m.area>.15*parent.area&&c.overlap(i,g.seed)>.8*m.area)return true;}
   return false;});
  for(int i:solids){boolean existing=false;for(G g:old)if(g.seed==i){g.box=masks.get(i).box;existing=true;break;}if(!existing)old.add(new G(i,masks.get(i).box,"coherent_silhouette"));}
  Set<Integer> protectedIds=new HashSet<>(solids);List<G> base=new ArrayList<>(parents);
  for(G g:old){boolean hidden=false;for(G q:originalParents){
    if(protectedIds.contains(g.seed)){if(!containers.contains(q.seed)&&iou(g.box,q.box)>.55&&c.overlap(g.seed,q.seed)>.8*masks.get(g.seed).area){hidden=true;break;}}
    else if(inter(g.box,q.box)/Math.max(1,g.box.area())>.70||iou(g.box,q.box)>.45){hidden=true;break;}}
   if(!hidden){boolean duplicate=false;for(G q:base)if(iou(g.box,q.box)>.65&&c.overlap(g.seed,q.seed)>.8*Math.min(masks.get(g.seed).area,masks.get(q.seed).area)){duplicate=true;break;}if(!duplicate)base.add(g);}}
  List<G> out=new ArrayList<>();for(G g:base){boolean known=false;for(Known b:named)if(iou(g.box,b)>.45){known=true;break;}if(!known)out.add(g);}
  for(G g:parents){List<Integer> matches=new ArrayList<>();for(int j=0;j<named.size();j++)if(iou(g.box,named.get(j))>.45)matches.add(j);
   if(matches.isEmpty()||g.support<2||g.coverage<.5)continue;boolean dup=false;for(G q:out)if(c.overlap(g.seed,q.seed)/(double)Math.max(1,Math.min(masks.get(g.seed).area,masks.get(q.seed).area))>.85){dup=true;break;}
   if(!dup){g.matched=matches;out.add(g);}}
  Set<Integer> surfaceIds=surfaces(c,protectedIds);
  Set<Integer> openGroundIds=new HashSet<>();for(G g:out)if(openGroundSeed(c,g.seed))openGroundIds.add(g.seed);
  // Glass cabinets and other structured solids may also be clipped and occluded.
  // Without depth, preserve independently supported assemblies rather than
  // interpreting that ambiguous 2D evidence as proof of background.
  out.removeIf(g->(surfaceIds.contains(g.seed)||openGroundIds.contains(g.seed))&&!strongClosedEvidence(c,g.seed,protectedIds)&&g.matched.isEmpty()
      &&!(g.support>=2&&g.coverage>=.25));
  // Unlike the existing occlusion-backed policy, do not propagate a new empty-
  // floor label into nested masks: an included foreground object must survive.
  surfaceIds.addAll(openGroundIds);
  Set<Integer> owned=new HashSet<>(surfaceIds);for(G g:out)owned.addAll(g.members);List<Contact> all=new ArrayList<>();
  for(int i=0;i<out.size();i++){G g=out.get(i);Mask m=masks.get(g.seed);Box b=g.box;double A=m.area,fill=A/Math.max(1,b.area()),ratio=b.w()/Math.max(1,b.h());
   if(!g.matched.isEmpty()||g.support<1||g.coverage<.45||!(.12<fill&&fill<.65)||ratio>.75)continue;BitSet expanded=dilate(m,3);
   for(int j=0;j<masks.size();j++){Mask q=masks.get(j);if(owned.contains(j)||q.score<.35||!(.03*A<=q.area&&q.area<=.8*A))continue;Box bb=q.box;
    if(bb.l>b.r+3||bb.r<b.l-3||bb.t>b.b+3||bb.b<b.t-3||c.overlap(g.seed,j)/Math.max(1,Math.min(A,q.area))>.4)continue;int touch=overlap(expanded,q.bits);
    if(touch>=Math.max(6,.003*Math.min(A,q.area)))all.add(new Contact(touch/(double)Math.max(1,q.area),i,j,touch));}
  }
  Comparator<Contact> order=Comparator.comparingDouble(Contact::strength).reversed().thenComparing(Comparator.comparingInt(Contact::owner).reversed()).thenComparing(Comparator.comparingInt(Contact::part).reversed()).thenComparing(Comparator.comparingInt(Contact::pixels).reversed());
  Map<Integer,List<Contact>> parts=new TreeMap<>();for(Contact a:all)parts.computeIfAbsent(a.part,k->new ArrayList<>()).add(a);List<Contact> accepted=new ArrayList<>();
  for(var list:parts.values()){list.sort(order);if(list.size()<2||list.get(0).strength>=list.get(1).strength*1.5)accepted.add(list.get(0));}
  int margin=Math.max(1,(int)Math.rint(Math.max(w,h)/192.0));for(int i=0;i<out.size();i++){G g=out.get(i);Box raw=masks.get(g.seed).box;
   if(raw.l<=margin||raw.t<=margin||raw.r>=w-margin||raw.b>=h-margin)continue;List<Contact> hits=new ArrayList<>();for(Contact a:accepted)if(a.owner==i)hits.add(a);hits.sort(order);
   for(Contact a:hits.subList(0,Math.min(2,hits.size()))){g.contacts.add(a.part);TreeSet<Integer> ids=new TreeSet<>(g.members);ids.add(a.part);g.members=new ArrayList<>(ids);g.box=g.box.plus(masks.get(a.part).box);g.kind="contact_supported";}}
  List<Candidate> result=new ArrayList<>();for(G g:out)result.add(g.freeze());return immutable(result);
 }
 private static <T> List<T> immutable(List<T> input){ return Collections.unmodifiableList(new ArrayList<>(input)); }
 private EvidenceSamFusion(){}
}
