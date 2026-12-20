package dev.sigmarix.quests;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.util.*;
import net.minecraft.world.World;

/** Only reuse vanilla full-cube hits across ticks, after checking the intervening air. */
final class QuestServerRay {
    private double x,y,z,dx,dy,dz,reach;
    private MovingObjectPosition hit;
    private Block solid;
    private int dimension;
    private boolean reusable;
    static MovingObjectPosition trace(EntityPlayerMP p,double distance,float partialTicks) {
        return new QuestServerRay().cast(p,distance,partialTicks);
    }
    MovingObjectPosition cast(EntityPlayerMP player,double distance,float partialTicks) {
        double sx=player.posX,sy=player.posY+player.getEyeHeight(),sz=player.posZ;
        Vec3 look=player.getLook(partialTicks);
        World world=player.worldObj;
        if(reusable && dimension==player.dimension && reach==distance && sx==x && sy==y && sz==z
                && look.xCoord==dx && look.yCoord==dy && look.zCoord==dz && unchanged(world))return hit;
        reusable=false;dimension=player.dimension;
        x=sx;y=sy;z=sz;dx=look.xCoord;dy=look.yCoord;dz=look.zCoord;reach=distance;
        // Walk chunk boundaries and clip before the first unloaded chunk. Check both
        // neighbours on exact corners since vanilla may visit either one first.
        double limit=loaded(world);
        if(limit<=0)return null;
        Vec3 eye=Vec3.createVectorHelper(x,y,z);
        hit=world.rayTraceBlocks(eye,eye.addVector(dx*limit,dy*limit,dz*limit));
        if(hit!=null && hit.typeOfHit==MovingObjectPosition.MovingObjectType.BLOCK && world.blockExists(hit.blockX,64,hit.blockZ)) {
            solid=world.getBlock(hit.blockX,hit.blockY,hit.blockZ);
            reusable=(solid==Blocks.stone || solid==Blocks.dirt || solid==Blocks.cobblestone || solid==Blocks.grass)
                && unchanged(world);
        }
        return hit;
    }
    private double loaded(World world) {
        int cx=MathHelper.floor_double(x)>>4,cz=MathHelper.floor_double(z)>>4;
        if(!world.blockExists(cx<<4,64,cz<<4))return 0;
        int stepX=dx>0?1:-1,stepZ=dz>0?1:-1;
        double tx=dx==0?Double.POSITIVE_INFINITY:(((cx+(dx>0?1:0))<<4)-x)/dx;
        double tz=dz==0?Double.POSITIVE_INFINITY:(((cz+(dz>0?1:0))<<4)-z)/dz;
        for(int hops=0;hops<16;hops++) {
            double next=Math.min(tx,tz);
            if(next>reach)return reach;
            boolean crossX=tx<=tz,crossZ=tz<=tx;
            if(crossX && crossZ && (!world.blockExists((cx+stepX)<<4,64,cz<<4) || !world.blockExists(cx<<4,64,(cz+stepZ)<<4)))return next-1e-5;
            if(crossX){cx+=stepX;tx+=16/Math.abs(dx);}
            if(crossZ){cz+=stepZ;tz+=16/Math.abs(dz);}
            if(!world.blockExists(cx<<4,64,cz<<4))return next-1e-5;
        }
        return 0;
    }
    private boolean unchanged(World world) {
        int i=MathHelper.floor_double(x),j=MathHelper.floor_double(y),k=MathHelper.floor_double(z);
        int a=hit.blockX,b=hit.blockY,c=hit.blockZ;
        if((Math.abs(i-a)+1)*(Math.abs(j-b)+1)*(Math.abs(k-c)+1)>64)return false;
        for(int xx=Math.min(i,a);xx<=Math.max(i,a);xx++)
            for(int zz=Math.min(k,c);zz<=Math.max(k,c);zz++) {
                if(!world.blockExists(xx,64,zz))return false;
                for(int yy=Math.min(j,b);yy<=Math.max(j,b);yy++)
                    if(world.getBlock(xx,yy,zz)!=(xx==a && yy==b && zz==c?solid:Blocks.air))return false;
            }
        return true;
    }
}
