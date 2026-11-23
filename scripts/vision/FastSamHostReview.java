import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.FastSamDecoder;

/** Host adapter only: the decoder, confidence, box suppression and mask projection are production. */
public final class FastSamHostReview {
    private static float[] floats(String name) throws Exception {
        byte[] bytes=Files.readAllBytes(Path.of(name));
        if(bytes.length%4!=0)throw new IllegalArgumentException("Float32 byte count");
        float[] values=new float[bytes.length/4];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values);
        return values;
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=5)throw new IllegalArgumentException("detections prototypes width height output");
        var decoded=new FastSamDecoder().decode(floats(args[0]),floats(args[1]),
            Integer.parseInt(args[2]),Integer.parseInt(args[3]));
        StringBuilder out=new StringBuilder("{\"candidates\":").append(decoded.candidatesAboveConfidence())
            .append(",\"selected\":").append(decoded.selectedBeforeEmptyMaskFilter()).append(",\"instances\":[");
        boolean comma=false;
        for(var mask:decoded.instances()){
            if(comma)out.append(',');comma=true;
            int[] tight={mask.imageWidth(),mask.imageHeight(),0,0};
            mask.forEachPixel((x,y)->{tight[0]=Math.min(tight[0],x);tight[1]=Math.min(tight[1],y);
                tight[2]=Math.max(tight[2],x+1);tight[3]=Math.max(tight[3],y+1);});
            out.append("{\"anchor\":").append(mask.anchorIndex()).append(",\"score\":").append(mask.score())
                .append(",\"area_pixels\":").append(mask.area()).append(",\"bbox_xyxy_original_pixels\":[")
                .append(mask.bboxLeft()).append(',').append(mask.bboxTop()).append(',')
                .append(mask.bboxRight()).append(',').append(mask.bboxBottom()).append("],\"tight_mask_bounds\":[")
                .append(tight[0]).append(',').append(tight[1]).append(',').append(tight[2]).append(',').append(tight[3]).append("]}");
        }
        out.append("]}");
        Files.writeString(Path.of(args[4]),out.toString());
    }
}
