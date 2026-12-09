# humanoid.json changes for the reverted non-Endfield models (Main applies; user tests in game)

Set in each model's humanoid.json (other keys unchanged). Full target files: ../clothjitter/legclip/magica-humanoid-variants/.

| model folder | change |
|---|---|
| 3.1蕾米埃尔-白 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 3.1蕾米埃尔-黑 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| Destroyer_破坏者休息室 | "cloth_solver": "xpbd" -> "magica" |
| Kuro_卡萝皮肤 | "cloth_solver": "xpbd" -> "magica" |
| RX_VepleySSR01_final | "cloth_solver": "xpbd" -> "magica" |
| 少女前线2：追放_芙铃_忻跃阳炎-P2 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 少女前线2：追放_芙铃_忻跃阳炎-P3 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 少女前线2：追放_黛烟_玉玲珑 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 柚叶泳装手肘修复 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 索米原皮 | "cloth_solver": "xpbd" -> "magica" |
| 罗蕾莱原皮 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 菲欧妮皮肤-白 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 菲欧妮皮肤-黑 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 蓝色星原：旅谣_米砂 | add "cloth_solver": "magica", "hip_cloth_contacts": true |
| 鸣潮_千咲1.03_最新 | "cloth_solver": "xpbd" -> "magica" |
| 鸣潮_心_双形态-修模绑骨后-心 | "cloth_solver": "xpbd" -> "magica" |
| 鸣潮_莉莉_护士服_修模绑骨后 | "cloth_solver": "xpbd" -> "magica" |
| 鸣潮_达妮娅-蓝色形态 | "cloth_solver": "xpbd_body" -> "magica", add "hip_cloth_contacts": true |

seraph and azrila (also reverted) are Endfield models: they get the original game cloth setup instead (see README.md).
