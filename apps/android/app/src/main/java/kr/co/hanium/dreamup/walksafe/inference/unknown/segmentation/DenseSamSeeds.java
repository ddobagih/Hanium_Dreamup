package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.List;

/**
 * Experimental wheel/deck supports from moments only. Pure; no model labels, scene coordinates,
 * depth, frame IDs, or persistent state. The 3-part lower assembly is NOT a full obstacle.
 * A fourth independent, upright part reaching an axle is required for a whole-box proposal.
 * Scores are geometric costs, not class probabilities. Not used for warnings or deletion.
 */
final class DenseSamSeeds {
    private DenseSamSeeds(){}
    // With pathological clutter, abstain; never truncate the list and lose a competing wheel.
    static final int MAX_MASKS=144;
    public record Support(int deck,int leftWheel,int rightWheel,int stem,
                          float l,float t,float r,float b,float cost){
        public boolean hasUpperEvidence(){return stem>=0;}
    }
    private record Shape(int i,TemporalSamPolicy.Part p,double w,double h,double ecc,double fill,double angle){}
    private record End(Shape wheel,double cost){}
    private static boolean overlaps(Shape a,Shape b){
        double x=Math.max(0,Math.min(a.p.r(),b.p.r())-Math.max(a.p.l(),b.p.l()));
        double y=Math.max(0,Math.min(a.p.b(),b.p.b())-Math.max(a.p.t(),b.p.t()));
        double same=x*y/(a.w*a.h+b.w*b.h-x*y+1e-8);
        return same>.69 && Math.hypot(a.p.cx()-b.p.cx(),a.p.cy()-b.p.cy())<
                .20*Math.sqrt(Math.min(a.w*a.h,b.w*b.h));
    }
    private static End wheel(Shape deck,List<Shape> all,boolean right){
        double dx=right?1:-1,tip=right?deck.p.r():deck.p.l(),slope=Math.tan(deck.angle);
        ArrayList<End> picks=new ArrayList<>();
        for(Shape q:all){
            if(q.i==deck.i||q.ecc>1.65||q.fill<.53||q.w/q.h<.60||q.w/q.h>1.55)continue;
            double size=Math.sqrt(q.w*q.h)/deck.w;if(size<.12||size>.58)continue;
            if((q.p.cx()-deck.p.cx())*dx<.36*deck.w)continue;
            double x=(q.p.cx()-tip)*dx/deck.w;
            double y=(q.p.cy()-deck.p.cy()-(q.p.cx()-deck.p.cx())*slope)/deck.w;
            // Axle at either end lies near the footboard axis, not an arbitrarily larger base.
            if(x<-.14||x>.42||y<-.25||y>.25)continue;
            double c=Math.hypot(x-.07,y)+.15*Math.abs(size-.28);
            picks.add(new End(q,c));
        }
        picks.sort(Comparator.comparingDouble(End::cost));
        if(picks.isEmpty())return null;
        End best=picks.get(0);
        for(int i=1;i<picks.size();i++)if(!overlaps(best.wheel,picks.get(i).wheel)
                &&picks.get(i).cost-best.cost<.095)return null;
        return best;
    }
    /** Display candidates only; a partial deck by itself must never be extrapolated to a rider or stem. */
    public static List<Support> proposals(List<TemporalSamPolicy.Part> ps,int width,int height){
        ArrayList<Support> result=new ArrayList<>();
        for(Support s:lowerEvidence(ps,width,height))if(s.hasUpperEvidence())result.add(s);
        return Collections.unmodifiableList(result);
    }
    /** Offline diagnostic only: includes untrusted partial supports, potentially from adjacent objects. */
    public static List<Support> lowerEvidence(List<TemporalSamPolicy.Part> ps,int width,int height){
        if(width<=0||height<=0||ps.size()>MAX_MASKS)return Collections.emptyList();
        ArrayList<Shape> ss=new ArrayList<>();
        for(int i=0;i<ps.size();i++){
            var p=ps.get(i);double w=p.r()-p.l(),h=p.b()-p.t();
            if(!(w>=2&&h>=2&&p.area()>=12&&p.b()>=height*.36&&
                    Float.isFinite(p.cx())&&Float.isFinite(p.cy())&&Float.isFinite(p.varX())&&
                    Float.isFinite(p.varY())&&Float.isFinite(p.covXY())))continue;
            double s=p.varX()+p.varY(),z=Math.hypot(p.varX()-p.varY(),2*p.covXY());
            double a=.5*Math.atan2(2*p.covXY(),p.varX()-p.varY());
            ss.add(new Shape(i,p,w,h,Math.sqrt(Math.max(0,s+z)/Math.max(.3,s-z)),p.area()/(w*h),a));
        }
        ArrayList<Support> raw=new ArrayList<>();
        for(Shape d:ss){
            if(d.w<width*.04||d.w>width*.52||d.w<1.65*d.h||d.ecc<2.55||
                    Math.abs(d.angle)>.47||d.fill<.24||d.fill>.94)continue;
            End e=wheel(d,ss,false),f=wheel(d,ss,true);if(e==null||f==null||e.wheel.i==f.wheel.i)continue;
            Shape a=e.wheel,b=f.wheel;
            double radiusRatio=Math.sqrt(a.w*a.h/(b.w*b.h));
            if(radiusRatio<.58||radiusRatio>1.75)continue;
            float l=Math.min(a.p.l(),d.p.l()),t=Math.min(Math.min(a.p.t(),b.p.t()),d.p.t());
            float r=Math.max(b.p.r(),d.p.r()),bot=Math.max(Math.max(a.p.b(),b.p.b()),d.p.b());
            double best=10,runner=10; Shape stem=null;
            for(Shape q:ss){
                // A nearly plumb trunk/post at the axle cannot justify a complete track.
                if(q.i==a.i||q.i==b.i||q.i==d.i||q.ecc<2.8||Math.abs(q.angle)<.98||
                        Math.abs(q.angle)>1.49||q.fill<.10||q.fill>.79||
                        q.h<.52*d.w||q.h>2.5*d.w||q.w>.7*d.w)continue;
                double ux=Math.cos(q.angle)/Math.sin(q.angle);
                double sx=Math.min(q.p.r(),Math.max(q.p.l(),q.p.cx()+(q.p.b()-q.p.cy())*ux));
                double da=Math.hypot(sx-a.p.cx(),q.p.b()-a.p.cy())/d.w;
                double db=Math.hypot(sx-b.p.cx(),q.p.b()-b.p.cy())/d.w;
                double c=Math.min(da,db);
                if(c>.27||q.p.t()>t-.38*d.w)continue;
                if(c<best){if(stem!=null&&!overlaps(stem,q))runner=best;best=c;stem=q;}
                else if(stem!=null&&!overlaps(stem,q))runner=Math.min(runner,c);
            }
            if(stem!=null&&runner-best<.14)stem=null;
            if(stem!=null){l=Math.min(l,stem.p.l());r=Math.max(r,stem.p.r());t=Math.min(t,stem.p.t());}
            raw.add(new Support(d.i,a.i,b.i,stem==null?-1:stem.i,l,t,r,bot,(float)(e.cost+f.cost)));
        }
        ArrayList<Support> out=new ArrayList<>();
        for(Support p:raw){
            boolean shared=false;
            for(Support q:raw)if(q!=p){
                boolean same=p.leftWheel==q.leftWheel&&p.rightWheel==q.rightWheel;
                if(same){
                    // Two plausible, different stems claiming the same axle pair => no owner.
                    if(p.stem>=0&&q.stem>=0&&p.stem!=q.stem){shared=true;break;}
                    if(q.cost<p.cost||(q.cost==p.cost&&q.deck<p.deck)){shared=true;break;}continue;
                }
                if(p.leftWheel==q.leftWheel||p.leftWheel==q.rightWheel||p.rightWheel==q.leftWheel||
                        p.rightWheel==q.rightWheel||(p.stem>=0&&p.stem==q.stem)){shared=true;break;}
            }
            if(!shared)out.add(p);
        }
        return Collections.unmodifiableList(out);
    }
}
