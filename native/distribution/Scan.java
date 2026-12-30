import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import javax.imageio.ImageIO;

// Disposable browser fixture only. Input and result stay on private pipes.
class Scan {
    public static void main(String[] args) throws Exception {
        var image = ImageIO.read(System.in);
        int width = image.getWidth(), height = image.getHeight();
        var rgb = image.getRGB(0, 0, width, height, null, 0, width);
        var source = new RGBLuminanceSource(width, height, rgb);
        var code = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)));
        System.out.print(code.getText());
    }
}
