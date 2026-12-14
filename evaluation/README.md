# Tools to evaluate the image processing pipeline

## Preparing the environment

### ONNX model

```bash
cd models
python -m venv venv
source venv/bin/activate         # venv\Scripts\activate on Windows
pip install -r requirements.txt
python set_up_onnx.py
```

### Images

Put JPEG images in `dataset/images`.

